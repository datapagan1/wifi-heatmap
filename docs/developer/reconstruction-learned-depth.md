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
- **Fixed size.** 364 × 252 pixels, 2 to 64 pictures. With `--upright` it writes a second
  pair with the same weights for 252 × 364 pixels. The trial app does not use that pair.

## Experimental bounded query attention fallback

[#294](https://github.com/datapagan1/wifi-heatmap/issues/294) follows the
S24+ trial termination during the first network's 25-picture run. Memory
pressure is plausible but the phone exit reason is not known. The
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
blocked original kernel. A desktop run guarantees
nothing about a phone. On one Galaxy S24+ (processor only, 4 threads, networks
`f19aa846` and `7b8224c1`) block128 finished 25 pictures in both runs. Sampled RSS
was 3.19 and 3.12 GB, the highest since the app started 3.24 GB both times: see the [trial results](https://github.com/datapagan1/wifi-heatmap/blob/main/trial/README.md).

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
  to the network's shape. Upright video needs the pair that `export_da3 --upright` makes.
- The exported network takes at most 64 pictures at once. A longer clip is split into
  windows that share 4 pictures. `--window` and `--overlap` change that, for less memory.
  There is no fixed number of windows, but memory grows with the clip: this reference
  holds about 1 MB of depth per picture and solves all windows in one dense matrix.
- No window reaches across lost tracking, a pose gap of more than 0.25 s or a jump of more
  than 0.5 m. A stretch with a single picture is not used.
- The size of the depth comes from the recorded camera path. The camera must get 0.1 m away
  from the middle of its path, or 0.5 m if there are several windows. The shared pictures tie the
  windows together: one least-squares fit with equal weights gives each window its size.
  A window that turns on the spot gets its size from its neighbours.
- A window no recorded path reaches has no size. Its pictures are left out and the result
  is partial. If no window has a size, the clip is refused.
- Each picture's depth is used once, from the window where it is farthest from an end.
- The package records per window the size from the path, the size used and how well the
  paths fit in metres, and per pair of windows what they disagree by. No limit is set on
  that yet. If only one window has a path, a wrong link leaves no trace in the fit.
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

Upright video: three of these homes rendered upright (308 × 444, about 53° wide), written
as sideways video with rotation 90. The original network is DA3 BASE in PyTorch with full
weights on the same prepared pictures. Walls found / correct:

| Home | From the recording | Exported pair, direct | Original network, direct | Depth, exported against original: typical / 95% |
| --- | ---: | ---: | ---: | ---: |
| 11000 | 59% / 100% | 59% / 100% | 58% / 100% | 0.8% / 1.7% |
| 11001 | 72% / 93% | 71% / 90% | 72% / 92% | 0.6% / 2.2% |
| 11002 | 45% / 76% | 49% / 84% | 45% / 75% | 0.6% / 1.7% |

Upright pictures see less to the sides, so the two tables are not a comparison of holding
the phone upright or sideways.

Windows on two of these homes, on an Intel processor (walls found / correct, and the share
of depth within 10 cm of the truth):

| Home | All at once | Windows of 16, sharing 4 | Sharing 8 |
| --- | ---: | ---: | ---: |
| 11000, 25 pictures | 72% / 97%, 93% | 71% / 97%, 86% | 71% / 97% |
| 11001, 36 pictures | 72% / 83%, 74% | 51% / 56%, 60% | 51% / 58% |

Windows are for clips that do not fit otherwise, not a better default. In 11001 their
depth is about 4% too long, which moves two long walls 23 and 24 cm off. The score
accepts 15 cm, so they count as not found.

**Six new homes, 31000 to 31005, scored once with rules fixed before.** Means of walls
found / correct within 15 cm, then a distance: from points along the true walls to the
nearest found wall of about the same direction, weighted by length. Only points with such
a wall within 30 cm count, so it leaves out missing walls and is not purely sideways error.

| Camera path | All at once | Windows of 16, sharing 4 | Sharing 8 |
| --- | ---: | ---: | ---: |
| exact | 62% / 77%, 9.4 cm | 63% / 79%, 10.1 cm | 67% / 83%, 9.3 cm |
| drifting to 0.5 m and 6° | 30% / 36%, 14.5 cm | 38% / 47%, 12.6 cm | 35% / 42%, 13.8 cm |

The means are close, but one home fell from 94% to 44% correct with 4 shared pictures and
to 77% with 8, more than the 15 points allowed before the run. So windows did not pass as
no worse, and sharing 8 did not gain the 5 points that would justify its extra work. Drift
costs far more than windows. All at once stays the default of this experimental computer
tool only. It is no choice for the app. All 36 results are in
[#290](https://github.com/datapagan1/wifi-heatmap/issues/290#issuecomment-8253620546).

Exploration afterwards on the same homes, not a held-out result: with the exact path, all
at once and every depth divided by its true size error, 9.4 cm becomes 7.5 cm. A perfect
size would remove only a part of the error.

**Small depth errors move the result a lot.** Preparing the same decoded pictures with the
original package changes the depth of 11002 by 0.9% (typical) and gives 65% / 88%. Making
all depth in 11001 0.5% longer gives 79% / 91%, and 2% shorter gives 43% / 47%, while 4%
longer still gives 80% / 92%. On another processor the same home gives 72% / 83%, and
0.1% longer depth 79% / 92%.

Much of that is the score. It accepts a wall within 15 cm. On the Intel processor one 3.5 m
wall is 15.1 cm off, and 14.2 cm with 0.5% longer depth, so the percentages jump when a long
wall crosses that line. They do not show that the wall step itself is unstable.
