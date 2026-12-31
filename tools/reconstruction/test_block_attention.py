import importlib.util
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from tools.reconstruction import block_attention as block


class InputTest(unittest.TestCase):
    def test_refuses_wrong_length_digest_and_existing_output(self):
        with tempfile.TemporaryDirectory() as folder:
            source, output = (Path(folder) / name for name in ("source", "output"))
            source.write_bytes(b"not the model")
            with self.assertRaisesRegex(ValueError, "length"):
                block.export(source, output)
            with patch.object(block, "BACK_BYTES", source.stat().st_size):
                with self.assertRaisesRegex(ValueError, "SHA-256"):
                    block.export(source, output)
            self.assertFalse(output.exists())
            output.write_bytes(b"existing")
            with self.assertRaises(FileExistsError):
                block.export(source, output)
            self.assertEqual(output.read_bytes(), b"existing")


def attention_model(blocked):
    import onnx
    from onnx import TensorProto as T
    from onnx import helper as h

    attention = h.make_node(
        "MultiHeadAttention",
        ["q", "k", "v"],
        ["y"],
        domain="com.microsoft",
        num_heads=4,
        scale=0.125,
    )
    nodes, constants = block.blocked_nodes(attention, "test") if blocked else ([attention], [])
    graph = h.make_graph(
        nodes,
        "trial",
        [h.make_tensor_value_info(x, T.FLOAT, ["B", "N", 64]) for x in ["q", "k", "v"]],
        [h.make_tensor_value_info("y", T.FLOAT, ["B", "N", 64])],
        constants,
    )
    result = h.make_model(
        graph,
        opset_imports=[h.make_opsetid("", 18), h.make_opsetid("com.microsoft", 1)],
        ir_version=10,
    )
    onnx.checker.check_model(result)
    return result


@unittest.skipUnless(importlib.util.find_spec("onnx"), "Optional ONNX required")
class GraphTest(unittest.TestCase):
    def test_rejects_mask_and_wrong_count(self):
        from onnx import helper as h

        attention = h.make_node(
            "MultiHeadAttention",
            ["q", "k", "v", "mask"],
            ["y"],
            domain="com.microsoft",
            num_heads=4,
            scale=0.125,
        )
        with self.assertRaisesRegex(ValueError, "Unexpected attention"):
            block.blocked_nodes(attention, "test")
        with self.assertRaisesRegex(ValueError, "Expected 16"):
            block.transform(attention_model(False))

    @unittest.skipUnless(importlib.util.find_spec("onnxruntime"), "Optional ORT required")
    def test_query_blocks_match_full_attention_for_dynamic_batch_and_length(self):
        import numpy as np
        import onnxruntime as ort

        options = ort.SessionOptions()
        options.intra_op_num_threads = 4
        options.enable_cpu_mem_arena = options.enable_mem_pattern = False
        full, chunked = [
            ort.InferenceSession(
                attention_model(mode).SerializeToString(),
                options,
                providers=["CPUExecutionProvider"],
            )
            for mode in (False, True)
        ]
        rng = np.random.default_rng(42)
        for batch, n in [(1, 7), (3, 128), (2, 129), (3, 257), (1, 2048)]:
            data = {x: rng.normal(size=(batch, n, 64)).astype(np.float32) for x in ("q", "k", "v")}
            expected = full.run(None, data)[0]
            actual = chunked.run(None, data)[0]
            self.assertEqual(actual.shape, (batch, n, 64))
            np.testing.assert_allclose(actual, expected, atol=2e-6, rtol=1e-5)


if __name__ == "__main__":
    unittest.main()
