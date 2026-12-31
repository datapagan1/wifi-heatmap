# Learned depth network for phones

`tools/reconstruction/export_da3.py` exports [Depth Anything 3](https://github.com/ByteDance-Seed/Depth-Anything-3)
BASE (code and weights Apache 2.0) to the two files that the separate depth
trial app runs. Tracked in [#282](https://github.com/datapagan1/wifi-heatmap/issues/282).
WiFi Heatmap itself does not contain or use this network.

```sh
git clone https://github.com/ByteDance-Seed/Depth-Anything-3 da3
git -C da3 checkout 3d835ec1a5802d64a8b8b15f817a1ab54809bfe4
# config.json and model.safetensors go into weights/, from huggingface.co/depth-anything/DA3-BASE
# at revision f4a6c9b3c95e41c82048423d3493a81ec3fa810e
python3 -m venv env
env/bin/pip install torch==2.16.0 torchvision==0.29.2 numpy==2.6.0 scipy==1.18.1 \
  onnx==1.24.0 onnx-ir==1.2.0 onnxscript==0.7.2 onnxruntime==1.32.0 \
  safetensors==0.8.0 einops==0.8.2 addict==2.4.0 omegaconf==2.4.0 \
  huggingface_hub==2.9.0 imageio==2.39.0 pillow==13.0.0 evo==1.39.0 \
  opencv-python-headless==4.11.0.86
env/bin/python -m tools.reconstruction.export_da3 da3 weights networks
```

The script refuses another revision, a changed checkout or other weights.
It needs about a minute and no graphics card. To avoid downloading CUDA, first
install `torch==2.16.0` and `torchvision==0.29.2` with
`--index-url https://download.pytorch.org/whl/cpu`.

- **Two parts.** The first looks at all pictures at once. The second works out
  depth for one picture, so its memory does not grow with the walk.
- **Attention.** PyTorch writes attention out with its whole score matrix. The
  script replaces it with ONNX Runtime's own operation, which can use a
  block-wise implementation on supported CPUs.
- **8 bits.** Weights are stored in 8 bits per channel, activations stay float.
- **Fixed size.** 364 × 252 pixels, 2 to 64 pictures.

## Experimental bounded query attention fallback

[#294](https://github.com/datapagan1/wifi-heatmap/issues/294) follows the
S24+ trial termination during the first network's 25-picture run. Memory
pressure is plausible but the phone exit reason is not yet known. The
[ORT v1.32.0 CPU implementation](https://github.com/microsoft/onnxruntime/blob/v1.32.0/onnxruntime/contrib_ops/cpu/bert/multihead_attention.cc#L205-L221)
can fall back to a full score matrix when the efficient kernel is unavailable.

```sh
# Optional host experiment, from the repository root.
python -m pip install onnx==1.24.0 numpy==2.3.5 protobuf==7.37.1
python -m tools.reconstruction.block_attention   networks/s364_back_f_q8.onnx networks/s364_back_block128_q8.onnx
```

The transformation requires the exact published back file produced above,
with 16 plain attention operators. It changes no learned weights or head
file. It pads **only queries** to a multiple of 128, runs each query block
against the full keys and values, then trims the padding. The softmax is
not approximated or split across keys. The exact transformed length is
125,959,483 bytes, SHA-256
`f19aa8469401d2f647af1ff9adcf09e5a2db17f7dd3c0decc510fc38547123ab`.
Two independent transformation runs produced those exact bytes.
The command refuses a mismatched input or output hash, unexpected operator
count/form or existing destination. No network file is stored in the repository,
and the existing trial APK does not accept this experimental variant.

Synthetic host measurement using actual Kotlin trial inference and ORT
Java 1.32.0, AMD EPYC 9V74, fresh JVM with 2 GiB heap, four CPU threads,
memory pattern and CPU arena disabled, same 25 bundled pictures. For fewer
views choose index `round(i * 24 / (n - 1))`, keeping matching camera data.
Compare the same subset only, not a 4-picture result against a 25-picture
reference. `ORT_DISABLE_FLASH_ATTENTION=1` forces the desktop fallback.
Peak RSS is whole-process GiB, timing includes model loading and inference.

| Views | Original normal RSS / s | Block128 normal RSS / s | Original forced fallback RSS / s | Block128 forced fallback RSS / s |
| ---: | ---: | ---: | ---: | ---: |
| 4 | 0.83 / 3.12 | 0.80 / 3.92 | 0.99 / 3.26 | 0.87 / 3.95 |
| 8 | 1.34 / 5.86 | 1.37 / 6.72 | 1.98 / 6.38 | 1.37 / 7.72 |
| 25 | 3.20 / 23.77 | 3.48 / 31.98 | Not run | 3.57 / 36.79 |

All output depth pixels were finite and positive. Within the **same**
kernel mode, original and block128 depth were bit-identical for 4 and 8
views (both modes) and 25 views (normal mode). Original forced fallback25
was intentionally not run to avoid a reproduced host OOM. Comparing blocked
25 fallback instead with original 25 normal yielded median relative
difference 0.254%, p95 1.023%, max 12.237%, RMSE 0.00189 in model depth
units. This is a different numerical execution path, **not** a same-path
equivalence or metric geometry score.

Chunking bounds score scratch under fallback, not the entire model's working
memory. It can be slower and use somewhat more memory than the efficiently
blocked original kernel. The smaller-view original trial remains the immediate
phone test. No S24+ memory, latency or accuracy guarantees follow from a
desktop run, and the variant must be independently reviewed and actually
tested before phone use.

The script prints each SHA-256 and fails if one is not the expected one. An Intel
computer with Python 3.13 and an AMD computer with Python 3.12 and CPU-only
PyTorch gave the same files. Running them is another matter: processors round
differently. The AMD computer's depth differed from the Intel reference by
0.16% typically and 3% at most.
