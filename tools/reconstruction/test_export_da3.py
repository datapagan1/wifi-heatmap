import unittest

from tools.reconstruction.export_da3 import fuse_attention, remove_notes

try:
    import numpy as np
    import onnx
    import onnxruntime
except ImportError:
    onnx = None


@unittest.skipIf(onnx is None, "optional ONNX and ONNX Runtime")
class ExportTest(unittest.TestCase):
    def attention(self, axis=-1, extra_output=None):
        """Attention written out as PyTorch exports it: 2 heads, 5 places, 3 channels each."""
        from onnx import TensorProto, helper

        shape = [1, 2, 5, 3]
        node = helper.make_node
        graph = helper.make_graph(
            [
                node("Identity", ["a"], ["q"]),
                node("Identity", ["b"], ["kt"]),
                node("Identity", ["c"], ["v"]),
                node("Mul", ["q", "scale"], ["qs"]),
                node("Mul", ["kt", "scale"], ["ks"]),
                node("MatMul", ["qs", "ks"], ["scores"]),
                node("Softmax", ["scores"], ["weights"], axis=axis),
                node("MatMul", ["weights", "v"], ["out"]),
            ],
            "main",
            [
                helper.make_tensor_value_info(name, TensorProto.FLOAT, dims)
                for name, dims in (("a", shape), ("b", [1, 2, 3, 5]), ("c", shape))
            ],
            [helper.make_tensor_value_info("out", TensorProto.FLOAT, shape)],
            [helper.make_tensor("scale", TensorProto.FLOAT, [], [0.7])],
            value_info=[
                helper.make_tensor_value_info(name, TensorProto.FLOAT, dims)
                for name, dims in (("q", shape), ("kt", [1, 2, 3, 5]), ("v", shape))
            ],
        )
        if extra_output:
            graph.output.append(
                helper.make_tensor_value_info(extra_output, TensorProto.FLOAT, [1, 2, 5, 5])
            )
        return helper.make_model(graph, opset_imports=[helper.make_opsetid("", 18)], ir_version=10)

    def run_model(self, model):
        random = np.random.default_rng(0)
        shapes = dict(a=(1, 2, 5, 3), b=(1, 2, 3, 5), c=(1, 2, 5, 3))
        inputs = {k: random.normal(size=s).astype(np.float32) for k, s in shapes.items()}
        session = onnxruntime.InferenceSession(
            model.SerializeToString(), providers=["CPUExecutionProvider"]
        )
        return session.run(None, inputs)[0]

    def test_fused_attention_gives_the_same_result(self):
        model = self.attention()
        expected = self.run_model(model)
        self.assertEqual(fuse_attention(model), 1)
        self.assertNotIn("Softmax", [n.op_type for n in model.graph.node])
        np.testing.assert_allclose(self.run_model(model), expected, atol=1e-6)

    def test_anything_else_stays_as_it_is(self):
        for options in (
            dict(axis=2),
            dict(axis=1),
            dict(extra_output="scores"),
            dict(extra_output="weights"),
        ):
            model = self.attention(**options)
            before = model.SerializeToString()
            expected = self.run_model(model)
            self.assertEqual(fuse_attention(model), 0, options)
            self.assertEqual(
                [n.op_type for n in model.graph.node],
                [n.op_type for n in type(model).FromString(before).graph.node],
            )
            np.testing.assert_array_equal(self.run_model(model), expected)
        self.assertEqual(fuse_attention(self.attention(axis=3)), 1)

    def test_scores_with_a_second_user_stay(self):
        model = self.attention()
        model.graph.node.add(op_type="Identity", input=["scores"], output=["copy"])
        self.assertEqual(fuse_attention(model), 0)

    def test_notes_do_not_change_the_file(self):
        plain, noted = self.attention(), self.attention()
        noted.graph.node[0].metadata_props.add(key="file", value="some/path.py")
        noted.graph.doc_string = "note"
        remove_notes(noted)
        self.assertEqual(noted.SerializeToString(), plain.SerializeToString())


if __name__ == "__main__":
    unittest.main()
