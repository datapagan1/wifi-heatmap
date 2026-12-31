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

For a clean measurement, close the app fully before each run. The result says
how many runs there were since the app started. If the app is ended during a
run, the next start says at which step. Too little memory is then likely, but
not certain.

## What it runs

Depth Anything 3 BASE (code and weights Apache 2.0), exported in two parts at
364 × 252 pixels with 8-bit weights. The first part looks at all pictures at
once, the second works out depth one picture at a time. ONNX Runtime runs both
on the processor with four threads. No graphics or AI chip is used.

| File | SHA-256 |
| --- | --- |
| `s364_back_f_q8.onnx` | `4e3262e3649c89f803bb48e75274939ec4fbadd54f040fcdb41f1b678b651d45` |
| `s364_head_f_q8.onnx` | `8c01fb353402cd5551a7ebff93b62d21b42a64dc02027e1496c0222cf1962b06` |

The files are not in the repository or the app. ONNX Runtime 1.32.0 is in the app
under the MIT licence. Its licence and third-party notices are bundled.

The bundled input is the synthetic home `random-11000`: 25 pictures one below
the other in `pictures.png`, camera positions and lens values in `cameras.f32`,
and in `reference-depth.f32` the depth a computer found for every eighth pixel.
The app compares its own result with that reference. This checks that the phone
computes the same thing. It says nothing about accuracy in a real home, and the
app draws no walls.

## Test it on a computer

The same code runs without a phone:

```sh
./gradlew :trial:testDebugUnitTest -PtrialNetworks=/folder/with/both/files
```

Without the property, the three tests that need the files are skipped.
