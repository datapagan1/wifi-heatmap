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

## From a recording to wall candidates

```sh
python -m tools.reconstruction.learned_recording RECORDING NEW_FOLDER \
  --network FOLDER_WITH_BOTH_FILES --clip 0 --floor-y -1.4
```

This needs NumPy, PyAV and ONNX Runtime, but not PyTorch. It takes one video clip,
keeps a picture after every 0.2 m of movement or 15° of turn, runs the two network
files, and hands the depth to [walls from observed height](reconstruction-observed-walls.md).
The result is a `wall_proposals` package marked `learned_assisted`. It is a candidate and
never changes a plan. `--floor-y` is the floor height in the recording's anchor axes.

- Pictures, intrinsics and poses are turned upright together, then cropped at the centre
  to the network's shape. Upright phone video is refused for now, because the exported
  network only takes landscape pictures.
- A clip that needs more than 64 pictures is refused, not shortened. This is a limit of
  the exported network, not of recordings.
- The size of the depth comes only from the recorded camera path. No scale correction is
  applied. The package records how well the two paths fit, in metres. No limit is set on
  that yet.
- A wall that crosses the recorded camera path of the segment is left out and counted.
  Without a usable path the result is partial.
- Only the chosen clip is used. The result is partial if the segment has more clips. The
  last picture can be up to 0.2 m or 15° before the end of the walk.

Four simulated homes, written as recordings with real H.264 video, against the earlier
direct run on the original pictures at the same network size (walls found / correct):

| Home | From the recording | Direct |
| --- | ---: | ---: |
| 11000 | 72% / 97% | 72% / 97% |
| 11001 | 70% / 80% | 73% / 80% |
| 11002 | 55% / 72% | 59% / 80% |
| 11004 | 81% / 99% | 80% / 100% |

These homes were used before, so this checks the chain and is no new evidence of quality.

**Small depth errors move the result a lot.** Preparing the same decoded pictures with the
original package changes the depth of 11002 by 0.9% (typical) and gives 65% / 88%. Making
all depth in 11001 0.5% longer gives 79% / 91%, and 2% shorter gives 43% / 47%, while 4%
longer still gives 80% / 92%. The wall step tolerates depth that is slightly long, not
depth that is slightly short.
