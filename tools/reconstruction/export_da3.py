"""Export Depth Anything 3 BASE to the two 8-bit ONNX files that the trial app runs.

The first file turns all pictures and cameras into features and poses. The second turns the
features of one picture into depth, so that memory does not grow with the number of pictures.
"""

import argparse
import hashlib
import inspect
import json
import subprocess
import sys
import tempfile
import textwrap
import types
from pathlib import Path

SOURCE_REVISION = "3d835ec1a5802d64a8b8b15f817a1ab54809bfe4"
WEIGHTS = {
    "config.json": "5e34115ebc17bd2d8d43033c5f72e9446ac8833fd61d3fa160b7e67e0bb5b7b5",
    "model.safetensors": "e01067dc1659613083d9145a9a2547ccdbe6ccbbf83c4fe7b3e8a4e2bdae78b5",
}
SIZE = (252, 364)  # height, width
UPRIGHT = (364, 252)
# Published without weights: extra outputs of the auxiliary ray branch, which depth does not use.
UNUSED = {
    f"model.head.scratch.output_conv2_aux.{level}.2.{kind}"
    for level in (1, 2, 3)
    for kind in ("weight", "bias")
}
FEATURES = ["f0", "f1", "f2", "f3"]
# part: file, attention blocks to replace, SHA-256
RESULTS = {
    "back": (
        "s364_back_f_q8.onnx",
        16,
        "5e350ec5ed8283a45b223f39e7f6cd37c0eef67ca2d4d9aa67fe1110719979a1",
    ),
    "head": (
        "s364_head_f_q8.onnx",
        0,
        "7b8224c1b772df7901f30dda6475b9598867624609db5045639e0f6d3c99e303",
    ),
}
# The same weights for each picture shape. The phone trial uses the first pair.
NETWORKS = {
    SIZE: RESULTS,
    UPRIGHT: {
        "back": (
            "s252x364_back_f_q8.onnx",
            16,
            "ec9bb8838f3d80da32b950f2d6ba8dee7a7e8b0d5cf7520fafce47ef8c53bfcc",
        ),
        "head": (
            "s252x364_head_f_q8.onnx",
            0,
            "b54acf2b8361cc43cb77c8e75231b8f5189c1136959aa2220f1116782eb47f35",
        ),
    },
}


def sha256(path):
    with Path(path).open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def check_inputs(source, weights):
    git = ["git", "-C", str(source)]
    revision = subprocess.run([*git, "rev-parse", "HEAD"], capture_output=True, text=True)
    changed = subprocess.run([*git, "status", "--porcelain"], capture_output=True, text=True)
    if revision.stdout.strip() != SOURCE_REVISION or changed.returncode or changed.stdout.strip():
        raise ValueError(f"Expected an unchanged checkout of {SOURCE_REVISION}")
    for name, expected in WEIGHTS.items():
        if sha256(weights / name) != expected:
            raise ValueError(f"Unexpected {name}")


def load_network(source, weights):
    import torch
    from safetensors.torch import load_file

    # The package imports viewers and exporters that this script does not need.
    sys.path.insert(0, str(source / "src"))
    unused = types.ModuleType("depth_anything_3.utils.export")
    unused.export = None
    sys.modules[unused.__name__] = unused
    if not hasattr(torch.jit, "script"):  # removed in recent PyTorch, only a speed-up here
        torch.jit.script = lambda function: function
    from depth_anything_3.api import DepthAnything3
    from depth_anything_3.model.dinov2.layers import rope

    # The size of the position table depends on the data, which an export cannot follow. A fixed,
    # longer table has the same entries.
    embedding = rope.RotaryPositionEmbedding2D
    code = textwrap.dedent(inspect.getsource(embedding.forward))
    data_dependent = "int(positions.max()) + 1"
    if code.count(data_dependent) != 1:
        raise ValueError("Unexpected position embedding")
    exec(code.replace(data_dependent, "64"), rope.__dict__)
    embedding.forward = rope.__dict__["forward"]

    network = DepthAnything3(**json.loads((weights / "config.json").read_text()))
    loaded = network.load_state_dict(load_file(weights / "model.safetensors"), strict=False)
    if set(loaded.missing_keys) != UNUSED or loaded.unexpected_keys:
        raise ValueError(f"Weights do not fit the network: {loaded}")
    return network.eval().float().model


def export_parts(network, folder, size):
    import torch
    from addict import Dict

    height, width = size

    class Back(torch.nn.Module):
        def __init__(self):
            super().__init__()
            self.n = network

        def forward(self, image, extrinsics, intrinsics):
            token = self.n.cam_enc(extrinsics, intrinsics, image.shape[-2:])
            features, _ = self.n.backbone(
                image,
                cam_token=token,
                export_feat_layers=[],
                ref_view_strategy="saddle_balanced",
            )
            pose = self.n._process_camera_estimation(features, height, width, Dict())
            return (*[f[0] for f in features], pose["extrinsics"])

    class Head(torch.nn.Module):
        def __init__(self):
            super().__init__()
            self.n = network

        def forward(self, f0, f1, f2, f3):
            out = self.n._process_depth_head([(f,) for f in (f0, f1, f2, f3)], height, width)
            return out["depth"], out["depth_conf"]

    pictures = 4
    extrinsics = torch.eye(4).repeat(1, pictures, 1, 1)
    extrinsics[0, :, 0, 3] = torch.arange(pictures) * 0.1
    intrinsics = torch.tensor([[320.0, 0, width / 2], [0, 320.0, height / 2], [0, 0, 1]])
    example = (
        torch.randn(1, pictures, 3, height, width, generator=torch.Generator().manual_seed(0)),
        extrinsics,
        intrinsics.repeat(1, pictures, 1, 1),
    )
    any_number = {1: torch.export.Dim("n", min=2, max=64)}
    options = dict(dynamo=True, opset_version=18, external_data=True)
    back, head = Back().eval(), Head().eval()
    with torch.no_grad():
        features = back(*example)[:4]
        torch.onnx.export(
            back,
            example,
            folder / "back.onnx",
            input_names=["image", "extrinsics", "intrinsics"],
            output_names=[*FEATURES, "pose"],
            dynamic_shapes=(any_number,) * 3,
            **options,
        )
        torch.onnx.export(
            head,
            tuple(f[:, :1] for f in features),
            folder / "head.onnx",
            input_names=FEATURES,
            output_names=["depth", "confidence"],
            **options,
        )


def fuse_attention(model):
    """Replace each written-out attention, which holds the whole score matrix in memory, by ONNX
    Runtime's own, which works in blocks. Returns how many were replaced."""
    import numpy as np
    from onnx import helper, numpy_helper

    graph = model.graph
    shapes = {v.name: [d.dim_value for d in v.type.tensor_type.shape.dim] for v in graph.value_info}
    producer = {name: node for node in graph.node for name in node.output}
    constants = {i.name: i for i in graph.initializer}
    users = {}
    for node in graph.node:
        for name in node.input:
            users.setdefault(name, []).append(node)
    outputs = {o.name for o in graph.output}

    def only_user(name):
        found = users.get(name, [])
        return found[0] if len(found) == 1 and name not in outputs else None

    def scalar(name):
        tensor = constants.get(name)
        return numpy_helper.to_array(
            producer[name].attribute[0].t if tensor is None else tensor
        ).item()

    def constant(name, values):
        graph.initializer.append(numpy_helper.from_array(np.array(values), name))
        return name

    joined = constant("fjoin", [0, 0, -1])
    replacement, dropped = {}, set()
    for softmax in [n for n in graph.node if n.op_type == "Softmax"]:
        scores = producer.get(softmax.input[0])
        product = only_user(softmax.output[0])
        axis = [a.i for a in softmax.attribute if a.name == "axis"] or [-1]
        # Anything but plain attention over the keys stays as it is.
        if (
            scores is None
            or scores.op_type != "MatMul"
            or only_user(scores.output[0]) is not softmax
            or axis[0] not in (-1, 3)
            or product is None
            or product.op_type != "MatMul"
            or product.input[0] != softmax.output[0]
        ):
            continue
        query, key = producer[scores.input[0]], producer[scores.input[1]]
        heads = shapes[query.input[0]][1]
        if query.op_type != "Mul" or key.op_type != "Mul" or heads < 1:
            raise ValueError("Unexpected attention")
        if shapes[product.input[1]][1] != heads:
            raise ValueError("Heads differ within one attention")
        name = f"fused{len(replacement)}"
        split = constant(name + "fsplit", [0, 0, heads, -1])
        nodes = []
        for source, order, part in (
            (query.input[0], [0, 2, 1, 3], "q"),
            (key.input[0], [0, 3, 1, 2], "k"),
            (product.input[1], [0, 2, 1, 3], "v"),
        ):
            turned = name + part + "t"
            nodes += [
                helper.make_node("Transpose", [source], [turned], turned, perm=order),
                helper.make_node("Reshape", [turned, joined], [name + part], name + part + "r"),
            ]
        nodes += [
            helper.make_node(
                "MultiHeadAttention",
                [name + "q", name + "k", name + "v"],
                [name + "o"],
                name,
                domain="com.microsoft",
                num_heads=heads,
                scale=float(scalar(query.input[1]) * scalar(key.input[1])),
            ),
            helper.make_node("Reshape", [name + "o", split], [name + "s"], name + "sr"),
            helper.make_node(
                "Transpose", [name + "s"], [product.output[0]], name + "st", perm=[0, 2, 1, 3]
            ),
        ]
        replacement[id(product)] = nodes
        dropped |= {id(scores), id(softmax)}
    nodes = []
    for node in graph.node:
        nodes += replacement.get(id(node), [] if id(node) in dropped else [node])
    del graph.node[:]
    graph.node.extend(nodes)
    model.opset_import.append(helper.make_opsetid("com.microsoft", 1))
    return len(replacement)


def remove_notes(model):
    """Drop PyTorch's debug notes. They name this script, so the same network would otherwise
    have a different SHA-256 after every rename."""
    graph = model.graph
    for item in (model, graph, *graph.node, *graph.initializer, *graph.value_info):
        item.ClearField("metadata_props")
        item.ClearField("doc_string")
    for value in (*graph.input, *graph.output):
        value.ClearField("metadata_props")
        value.ClearField("doc_string")


def finish(source, output):
    """Fuse attention, then store weights in 8 bits per channel. Activations stay float."""
    import onnx
    from onnxruntime.quantization import QuantType, quantize_dynamic

    model = onnx.load(source)
    replaced = fuse_attention(model)
    fused = source.with_name("fused-" + source.name)
    onnx.save(model, fused, save_as_external_data=True, location=fused.name + ".data")
    quantize_dynamic(
        fused,
        output,
        weight_type=QuantType.QInt8,
        per_channel=True,
        op_types_to_quantize=["MatMul", "Gemm"],
        extra_options={"DefaultTensorType": onnx.TensorProto.FLOAT},
    )
    model = onnx.load(output)
    remove_notes(model)
    output.write_bytes(model.SerializeToString(deterministic=True))
    return replaced


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path, help="Depth-Anything-3 checkout")
    parser.add_argument("weights", type=Path, help="folder with DA3-BASE weights and config")
    parser.add_argument("output", type=Path, help="new folder for the two files")
    parser.add_argument("--upright", action="store_true", help="for upright pictures")
    args = parser.parse_args()
    size = UPRIGHT if args.upright else SIZE
    check_inputs(args.source, args.weights)
    args.output.mkdir()
    with tempfile.TemporaryDirectory(dir=args.output) as folder:
        folder = Path(folder)
        export_parts(load_network(args.source, args.weights), folder, size)
        wrong = []
        for part, (name, blocks, expected) in NETWORKS[size].items():
            replaced = finish(folder / f"{part}.onnx", args.output / name)
            found = sha256(args.output / name)
            print(f"{name}: {replaced} attention blocks replaced, SHA-256 {found}")
            if replaced != blocks:
                wrong.append(f"{name}: expected {blocks} replaced attention blocks")
            if found != expected:
                wrong.append(f"{name}: expected SHA-256 {expected}")
    if wrong:
        sys.exit("\n".join(["Not the expected files:", *wrong]))


if __name__ == "__main__":
    main()
