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
  script replaces it with ONNX Runtime's own operation, which works in blocks.
- **8 bits.** Weights are stored in 8 bits per channel, activations stay float.
- **Fixed size.** 364 × 252 pixels, 2 to 64 pictures.

The script prints each SHA-256 and fails if one is not the expected one. An Intel
computer with Python 3.13 and an AMD computer with Python 3.12 and CPU-only
PyTorch gave the same files. Running them is another matter: processors round
differently. The AMD computer's depth differed from the Intel reference by
0.16% typically and 3% at most.
