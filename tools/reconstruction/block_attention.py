"""Experimental fixed-query-block variant of the exact DA3 BASE back network.

Keep full keys/values for each query block, so softmax is never split or approximated.
No downloads or changes to the existing model, head, or Android trial acceptance.
"""

import argparse
import hashlib
import json
import math
from pathlib import Path

from tools.reconstruction.export_da3 import RESULTS

BLOCK = 128
BACK_BYTES = 125_903_455
BLOCKED_BYTES = 125_959_483
BLOCKED_SHA256 = "f19aa8469401d2f647af1ff9adcf09e5a2db17f7dd3c0decc510fc38547123ab"


def blocked_nodes(original, prefix, block=BLOCK):
    """Replace one plain float32, unmasked MHA with sequential query-only attention."""
    import numpy as np
    from onnx import TensorProto as T
    from onnx import helper as h
    from onnx import numpy_helper as nh

    attrs = {a.name: h.get_attribute_value(a) for a in original.attribute}
    if (
        original.domain != "com.microsoft"
        or original.op_type != "MultiHeadAttention"
        or len(original.input) != 3
        or not all(original.input)
        or len(original.output) != 1
        or not original.output[0]
        or set(attrs) != {"num_heads", "scale"}
        or type(attrs["num_heads"]) is not int
        or attrs["num_heads"] < 1
        or not math.isfinite(attrs["scale"])
        or attrs["scale"] <= 0
        or type(block) is not int
        or block < 1
    ):
        raise ValueError("Unexpected attention operation")

    def p(name):
        return prefix + "_" + name

    q, k, v = original.input
    output = original.output[0]
    nodes, constants = [], []

    def c(name, value):
        constants.append(nh.from_array(np.array(value, dtype=np.int64), p(name)))
        return p(name)

    def node(op, inputs, name, **kwargs):
        out = p(name)
        nodes.append(h.make_node(op, inputs, [out], name=out, **kwargs))
        return out

    shape = node("Shape", [q], "shape")
    batch, n, hidden = [
        node("Gather", [shape, c(f"d{i}", i)], f"size{i}", axis=0) for i in range(3)
    ]
    size = c("block", block)
    minus = c("blockminus1", block - 1)
    blocks = node("Div", [node("Add", [n, minus], "ceil_num"), size], "blocks")
    padded = node("Mul", [blocks, size], "padded")
    extra = node("Sub", [padded, n], "extra")
    axis0 = c("axis0", [0])

    def vector(items, name):
        return node(
            "Concat",
            [node("Unsqueeze", [x, axis0], name + f"_{i}") for i, x in enumerate(items)],
            name,
            axis=0,
        )

    zero = c("zero", 0)
    pads = vector([zero, zero, zero, zero, extra, zero], "pads")
    qpad = node("Pad", [q, pads], "qpad", mode="constant")
    reshape = node("Reshape", [qpad, vector([batch, blocks, size, hidden], "qshape")], "q4")
    qblocks = node("Transpose", [reshape], "qblocks", perm=[1, 0, 2, 3])
    body_nodes = [
        h.make_node("Gather", [qblocks, p("i")], [p("query")], axis=0),
        h.make_node("Identity", [p("cond")], [p("nextcond")]),
        h.make_node(
            "MultiHeadAttention",
            [p("query"), k, v],
            [p("attn")],
            domain="com.microsoft",
            **attrs,
        ),
    ]
    body = h.make_graph(
        body_nodes,
        p("body"),
        [
            h.make_tensor_value_info(p("i"), T.INT64, []),
            h.make_tensor_value_info(p("cond"), T.BOOL, []),
        ],
        [
            h.make_tensor_value_info(p("nextcond"), T.BOOL, []),
            h.make_tensor_value_info(p("attn"), T.FLOAT, ["B", block, "H"]),
        ],
    )
    true = p("true")
    constants.append(nh.from_array(np.array(True), true))
    scan = node("Loop", [blocks, true], "scan", body=body)
    reorder = node("Transpose", [scan], "reorder", perm=[1, 0, 2, 3])
    flattened = node("Reshape", [reorder, vector([batch, padded, hidden], "outshape")], "flat")
    starts, axes = c("starts", [0]), c("slice_axis", [1])
    ends = node("Unsqueeze", [n, axis0], "ends")
    nodes.append(h.make_node("Slice", [flattened, starts, ends, axes], [output], name=p("trim")))
    return nodes, constants


def transform(model):
    """Exactly the 16 known MHA nodes; retain every original weight and other operator."""
    import onnx

    graph = model.graph
    existing = {
        v.name for v in (*graph.input, *graph.output, *graph.initializer, *graph.value_info)
    }
    for node in graph.node:
        existing.update([node.name, *node.input, *node.output])
    if any(name.startswith("block_q_") for name in existing):
        raise ValueError("Generated attention names collide with input graph")

    replacements, constants = [], []
    count = 0
    for node in graph.node:
        if node.domain == "com.microsoft" and node.op_type == "MultiHeadAttention":
            new, values = blocked_nodes(node, "block_q_" + str(count))
            replacements.extend(new)
            constants.extend(values)
            count += 1
        else:
            replacements.append(node)
    if count != RESULTS["back"][1]:
        raise ValueError(f"Expected {RESULTS['back'][1]} attention nodes, found {count}")
    graph.initializer.extend(constants)
    del graph.node[:]
    graph.node.extend(replacements)
    onnx.checker.check_model(model)


def export(source, output):
    source, output = Path(source), Path(output)
    if output.exists():
        raise FileExistsError(output)
    if source.stat().st_size != BACK_BYTES:
        raise ValueError("Unexpected source network length")
    with source.open("rb") as stream:
        raw = stream.read(BACK_BYTES + 1)
    if len(raw) != BACK_BYTES or hashlib.sha256(raw).hexdigest() != RESULTS["back"][2]:
        raise ValueError("Unexpected source network SHA-256")
    import onnx

    model = onnx.load_model_from_string(raw)
    transform(model)
    result = model.SerializeToString(deterministic=True)
    actual = hashlib.sha256(result).hexdigest()
    if len(result) != BLOCKED_BYTES or actual != BLOCKED_SHA256:
        raise ValueError(f"Unexpected transformed bytes ({len(result)}, SHA-256 {actual})")
    with output.open("xb") as stream:
        stream.write(result)
    return dict(block=BLOCK, source_sha256=RESULTS["back"][2], bytes=len(result), sha256=actual)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path, help="Exact existing back ONNX file")
    parser.add_argument("output", type=Path, help="New local blocked-back ONNX file")
    args = parser.parse_args()
    print(json.dumps(export(args.source, args.output), indent=2))


if __name__ == "__main__":
    main()
