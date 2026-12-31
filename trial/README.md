# Depth trial

A small, separate Android app that answers one question: can a phone run the
exported depth network, how long does it take, and how much memory and heat
does it cost? See [#282](https://github.com/datapagan1/wifi-heatmap/issues/282).

It is not part of WiFi Heatmap and has no release build. It asks for no
permission, so it cannot reach the internet, the camera or your surveys.

## Use it

1. Install `trial-debug.apk`. It needs a 64-bit ARM phone.
2. Copy the two network files to the phone, tap **Choose the two network files**
   and select both. The app checks their SHA-256 and keeps a private copy.
3. Close other apps, tap **Start** and leave the screen on. Leaving the app
   cancels the run.
4. Tap **Copy result**. Uninstalling the app also removes the network files.

For a clean measurement, force-stop Depth trial in Android's app settings and
open it again before each run. The result shows the process ID and the run number:
a new ID means a fresh start, and the number restarts when the screen is rebuilt. If the app is ended during a
run, the next start shows the last recorded stage and, on Android 11 or
later, the system's exit reason if a unique record matches the process and
time. Low-memory termination, a native crash and an ambiguous signal are
different outcomes. The last PSS/RSS sample is **not** peak memory, and a
missing exit record does not establish why the run stopped. The report
contains only this app's synthetic trial progress and its own exit
metadata; no system trace or survey data is collected. Old stage-only
markers cannot identify an exact exit record.

## What it runs

Depth Anything 3 BASE (code and weights Apache 2.0), exported in two parts at
364 × 252 pixels with 8-bit weights. The first part looks at all pictures at
once, the second works out depth one picture at a time. ONNX Runtime runs both
on the processor with four threads. No graphics or AI chip is used.

| File | SHA-256 |
| --- | --- |
| `s364_back_f_q8.onnx` | `5e350ec5ed8283a45b223f39e7f6cd37c0eef67ca2d4d9aa67fe1110719979a1` |
| `s364_head_f_q8.onnx` | `7b8224c1b772df7901f30dda6475b9598867624609db5045639e0f6d3c99e303` |

The files are not in the repository or the app;
`docs/developer/reconstruction-learned-depth.md` explains how to export them. ONNX Runtime 1.32.0 is in the app
under the MIT licence. Its licence and third-party notices are bundled.

The bundled input is the synthetic home `random-11000`: 25 pictures one below
the other in `pictures.png`, camera positions and lens values in `cameras.f32`,
and in `reference-depth.f32` the depth a computer found for every eighth pixel.
The app compares its own result with that reference. Processors round
differently, so a small difference is normal; the app shows it and does not
judge it. It says nothing about accuracy in a real home, and the app draws no
walls.

| Processor | Typical difference | Largest |
| --- | --- | --- |
| Intel Xeon, which made the reference | 0.000% | 0.000% |
| AMD EPYC 9V74 | 0.157% | 2.968% |

## Test it on a computer

The same code runs without a phone:

```sh
./gradlew :trial:testDebugUnitTest -PtrialNetworks=/folder/with/both/files
```

The tests require usable depth and print the difference. Without the property,
the three tests that need the files are skipped.
