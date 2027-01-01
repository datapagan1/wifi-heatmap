# Depth trial

A small, separate Android app that answers one question: can a phone run the
exported depth network, how long does it take, and how much memory and heat
does it cost? See [#282](https://github.com/datapagan1/wifi-heatmap/issues/282).

It is not part of WiFi Heatmap and has no release build. The only permission it
asks for is the camera, and only for [Two lenses together](#two-lenses-together),
[Taped depth](#taped-depth), and [Depth gaps](#depth-gaps). It cannot reach the internet or your surveys.

## Use it

1. Install `trial-debug.apk`. It needs a 64-bit ARM phone.
2. Copy a first and the second network file (below) to the phone, tap **Choose the two network files**
   and select both. The app checks their SHA-256 and keeps a private copy.
3. Close other apps, tap **Run 4 pictures** and leave the screen on. Leaving
   the app cancels the run. If that works, try 8. With 16 or all 25,
   Android may close the app. Finished results stay on the screen,
   also after that.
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

## Check the cameras

**Check the cameras** lists what Android says about the rear cameras: which
lenses one camera joins, how well their timing matches, which picture sizes two
lenses have in common, and which calibration values exist. It opens no camera
and takes no picture. It asks for no permission: without the camera permission
Android hides the calibration values, but names them. A listed pair is not proof that both lenses
deliver pictures together. See
[#331](https://github.com/datapagan1/wifi-heatmap/issues/331).

## Two lenses together

**Two lenses together** asks for the camera permission and streams two rear
lenses of one joined camera for 20 seconds: the two with the widest view that
share a picture size, 640 x 480 where both have it. It reads only the time and
the capture settings of each picture, then closes it. **No picture is saved,
shown, logged or sent.**

The result lists the joined camera's sync type, each lens's calibration, the
frame rate and gaps, how far apart in time the two exposures of one capture start
and have their midpoint, the capture values (exposure, focus, stabiliser shift,
lens values, crop, distortion correction), missing, failed and lost captures, and
the gyroscope rate, fastest turn and drift. Times are differences, never clock
readings. Android can report a capture whose picture never arrives, so captures with
exactly one picture from each lens are counted and timed apart: only they show that
the lenses deliver pairs. Run it with the stabiliser on and off, turning the phone gently,
and tap **Copy result** after each. A request to switch the stabiliser or fix the
focus is not proof that the phone did so; the reported values are. One run on one
phone does not show how other phones behave. See
[#331](https://github.com/datapagan1/wifi-heatmap/issues/331).

## Taped depth

**Taped depth** compares ARCore's raw and smoothed depth with a distance you
taped, and its sideways travel with a length you taped. It needs Google Play
Services for AR and a phone with ARCore depth. **No picture, depth image or list
of positions is saved or sent**, only the numbers in the result. See
[#239](https://github.com/datapagan1/wifi-heatmap/issues/239).

Begin with one run at 2 m. The other distances are only worth it if that one is
clear.

1. Pick a flat, patterned wall or a closed door with a table in front of it. Lay
   the phone on its long side with its back against a low box or book and the
   camera above that, so that it stays upright. Box and phone slide together.
   Mark two places on the table; about 1 m apart is better than a short slide.
   Do not trust the table to be parallel to the wall: at **both** marks, tape the
   distance from the lens to the wall and from the left and the right end of the
   phone to the wall. Note all six values. The two ends show how far the phone
   is turned.
2. Choose 1, 2 or 3 m and enter the slide length, 20 to 200 cm. Keep the wall in
   the yellow circle, the part that is measured. Move the phone a little until
   the screen says **Tracking**, then tap **Start**.
3. Rest the phone at the left mark, tap the large button and hold still until it
   asks for the next tap. Slide to the right mark, rest and tap. Go on until the
   seventh tap: out, back, out, back, out, back.
4. Tap **Copy result**.

A leg is `void` if tracking was lost or no camera picture came for more than
200 ms, during it or at either of its marks; it gets no depth lines. A depth
image counts for a leg only if it was taken while the phone was moving. `wide`
counts the images whose points spread enough to fit a plane. That does not make
the plane accurate; see `residual_mm`. The result gives no verdict; compare it
with your tape measurements and their uncertainty afterwards. Leaving the screen
stops the run.

## Depth gaps

Version 9 separates raw-depth acquisition, confidence acquisition, timestamp
and dimension mismatches, and metadata/close exceptions. It reports raw image
stamp freshness independently of successful depth-confidence pairing, signed
timestamp mismatch range and direction, counts matching previously observed raw
stamps or same-callback smoothed/camera stamps, first mismatched dimensions, and bounded counts of
exception classes by stage (never messages or images). It does not relax the
pairing rule or restart after raw-only failure. The matched joint
`NotYetAvailable` trigger is unchanged.

The updated report counts which image timestamps advanced on each sampled
tracked callback, independently of confidence checks. Each timestamp must
exceed the largest positive value already seen for that source. The four
counts cover both, raw only, smoothed only and neither. The report also shows
the longest span with no observed advance. This can include failed reads and
repeated timestamps. A joint unavailable span requires two explicit refusals.

After the marked gap, compare the first callback where both timestamps
advance with the first where both streams pass the trial’s strict admission
checks. Confidence timing can delay the latter. Timestamp agreement alone
cannot establish pixel alignment.

This isolated diagnostic compares a control walk with an experimental depth-mode
toggle after at least five seconds of simultaneous raw and smoothed
`NotYetAvailable` and at least one metre of estimated horizontal displacement
during uninterrupted sampled tracking. Both modes mark the same qualifying
moment and report time until both streams are fresh, the next tracked pose and
post-mark tracking interruptions; only the experimental mode toggles. Use a
fresh screen/session for every run. Compare control, experimental, control on
the same ordinary route; without a qualifying control gap no comparison is
possible. Initial untracked callbacks are separate from tracking losses.
The same shared 350 ms interval after fresh admission is used in both modes;
misses retry on the next new tracked camera frame. Old images, missing confidence,
resource exhaustion and other errors are counted separately.

The experimental run can try once: close both images, disable depth, call
`Session.update()` once, and restore the original configuration even if the
attempt fails. No old frame is reused after that update. If restoration fails,
stop and reopen the trial. It reports numeric acquisition counts and gap times,
relative light estimate, and elapsed time/translation/full quaternion angle to
the first sampled tracked pose after the attempt. Both-fresh recovery means
both images were fresh on the same sampled callback, not verified anchor
continuity. Timing excludes unobserved intervals longer than 500 ms. A
successful toggle or one control/restart pair does not establish a root cause;
this is not a survey-app fix. No Wi-Fi readings, floor, recording, images or
coordinates are saved or transferred.

## What it runs

Depth Anything 3 BASE (code and weights Apache 2.0), exported in two parts at
364 × 252 pixels with 8-bit weights. The first part looks at all pictures at
once, the second works out depth one picture at a time. ONNX Runtime runs both
on the processor with four threads. No graphics or AI chip is used.

| File | SHA-256 |
| --- | --- |
| `s364_back_f_q8.onnx`, first part, original | `5e350ec5ed8283a45b223f39e7f6cd37c0eef67ca2d4d9aa67fe1110719979a1` |
| `s364_back_block128_q8.onnx`, first part, block128 | `f19aa8469401d2f647af1ff9adcf09e5a2db17f7dd3c0decc510fc38547123ab` |
| `s364_head_f_q8.onnx`, second part | `7b8224c1b772df7901f30dda6475b9598867624609db5045639e0f6d3c99e303` |

Choose one of the two first parts and the second part. Both first parts have the
same weights. block128 works through the pictures in small blocks, which bounds
the memory. The app keeps the first part chosen last and names it in every
result. To compare the two, choose the other one. Files kept by
version 1 or 2 are not used; choose them again.

The files are not in the repository or the app;
`docs/developer/reconstruction-learned-depth.md` explains how to export them. ONNX Runtime 1.32.0 is in the app
under the MIT licence. Its licence and third-party notices are bundled.

The bundled input is the synthetic home `random-11000`: 25 pictures one below
the other in `pictures.png`, camera positions and lens values in `cameras.f32`,
and in `reference-depth.f32` the depth a computer found for every eighth pixel:
first from the first 4 pictures alone, then from 8, 16 and all 25.
The app compares its own result with that reference. Processors round
differently, so a small difference is normal; the app shows it and does not
judge it. It says nothing about accuracy in a real home, and the app draws no
walls.

| Processor | Typical difference | Largest |
| --- | --- | --- |
| Intel Xeon, which made the reference | 0.000% | 0.000% |
| AMD EPYC 9V74 | 0.157% | 2.968% |

## Gaussian splat trial

A second question in the same app: can the phone train a Gaussian splat with
[Brush](https://github.com/ArthurBrussee/brush), how long does it take, and
what does it cost in memory and heat? See
[#312](https://github.com/datapagan1/wifi-heatmap/issues/312). A splat is a 3D
view. It is no floor plan and measures no walls.

1. Copy the library (below) to the phone. Tap **Gaussian splat trial**, then
   **Choose the Brush library**. The app keeps it only if its SHA-256 is the
   expected one, and checks that again before every run.
2. Close other apps, tap **Train 100 steps** and leave the screen on. Leaving
   the screen ends the run, because Brush itself cannot stop.
3. Go back and open the screen again. **Train 500 steps** is there once the
   short run has finished with this library.
4. Tap **Copy result**. **Save the splat** exports the last finished run as a
   PLY file, which splat viewers can open. A run that fails or is ended leaves
   the last finished splat as it was.

Brush sets up the graphics chip once per process, so each run gets a new
process. Memory and heat are read from before the preparation; its time and the
training time are shown apart. What Android or the driver keeps between two
processes, such as compiled shaders or a warm phone, still counts for the second
run.

It runs in a process of its own, so that a crash of the graphics driver does
not take the main screen with it. Brush's own log, with the graphics chip and
the reason of a panic, is part of the result. That is no security boundary: the library is
code with the same rights as this app, including the camera once you allow it. The app holds no
user data.
If a run ended early, the next start of the screen shows how far it came.

The input is the same synthetic home. `assets/sparse` holds its cameras in
metres and 29,295 start points from `reference-depth.f32`. Every seventh
picture is held out: it gives no start point and no training, and Brush scores
it at the end. The depth network had seen all 25 pictures, so this score only
shows that the phone does the same as a computer. Reference: the same library
built for a PC, called through the same two functions, on one core without a
graphics card.

| Steps | Time | Held-out pictures | Splat file |
| ---: | ---: | --- | ---: |
| 10 | 12 s | 20.0 dB, SSIM 0.762 | 6.9 MB |
| 100 | 94 s | 20.6 dB, SSIM 0.782 | 6.9 MB |
| 500 | 628 s | 21.0 dB, SSIM 0.784 | 9.2 MB |

The start points already carry most of the picture. These short runs measure
cost, not how good a splat can get.

On an S24+ (SM-S926B, Android 17, Xclipse 940), with the same library:

| Steps | Time of the whole training call | Highest sampled PSS | Splats |
| ---: | ---: | ---: | ---: |
| 100 | 36.1 s | 2305 MB | 29,295 |
| 500 | 16.5 s | 685 MB | 33,915 |

The time includes graphics set-up, loading, the score and the export, so it is
no time per step. The 100-step run came first; a cold start may explain its
time and memory, but that was not measured.

**The score Brush makes on this phone does not describe the saved file.** It
said PSNR NaN and SSIM 0.138, then 25.6 dB and 0.139. The app marks it as not
reliable; the cause is not known. Drawn on a computer by one separate program,
`python -m tools.evaluation.splat_views FILE.ply`, the phone's files are
comparable to the computer's in this small test:

| Saved file | 01.png | 08.png | 15.png | 22.png | Mean |
| --- | ---: | ---: | ---: | ---: | --- |
| Phone, 100 steps (`354b21ba`) | 17.3 | 20.8 | 21.3 | 28.1 | 21.9 dB, SSIM 0.819 |
| Computer, 100 steps (`1ba18219`) | 17.3 | 20.6 | 21.5 | 27.8 | 21.8 dB, SSIM 0.819 |
| Phone, 500 steps (`276ab3e3`) | 17.6 | 20.7 | 23.5 | 26.9 | 22.2 dB, SSIM 0.833 |
| Computer, 500 steps (`f7f85f50`) | 17.5 | 20.5 | 21.7 | 24.9 | 21.2 dB, SSIM 0.821 |

All values in the files are finite. The program is not Brush's renderer, so
compare these rows only with each other. Four pictures do not show that training
on the phone is numerically the same: it uses a loss related to the score. They
say nothing about longer runs or about geometry.

<details>
<summary>SHA-256 of the four files</summary>

- Phone, 100 steps: `354b21ba6460a9816bc1c823ff72e643efc2dc3d03500e54f8e8c4fc8ef1f22e`
- Computer, 100 steps: `1ba182195ae8d6894bd56058a67d0175b7c14968c186315abef47e081a9cbcde`
- Phone, 500 steps: `276ab3e33c8bd718fe9daddae8cc19fb4e271d856bea269be357562eb0b2ffd8`
- Computer, 500 steps: `f7f85f507a24a84736e97cdd7f1f183e814d55366074e56401897a61c80ab973`

</details>

### Build the library

It is not in the repository or the app: 164 MB, from Brush `9ce208b` (Apache 2.0)
with `brush.patch`. The patch adds the two functions the app calls, keeps the name of
the graphics chip for the log, and replaces a file picker that does not compile
for Android. Used here: Rust 1.100.1, NDK r27c.

```sh
git clone https://github.com/ArthurBrussee/brush && cd brush
git checkout 9ce208beca10fadf427af5e4a9eb0bdaf84dc240
git apply /path/to/wifi-heatmap/trial/brush.patch
rustup target add aarch64-linux-android
N=$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER=$N/aarch64-linux-android29-clang
export CC_aarch64_linux_android=$N/aarch64-linux-android29-clang
export CXX_aarch64_linux_android=$N/aarch64-linux-android29-clang++
export AR_aarch64_linux_android=$N/llvm-ar CARGO_PROFILE_RELEASE_DEBUG=0
export CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS="-C link-arg=-Wl,-z,max-page-size=16384 -C strip=symbols"
cargo build --release --locked -p brush-c --target aarch64-linux-android
```

| | SHA-256 |
| --- | --- |
| `Cargo.lock` | `73144d2c6de357f8615cb6861c6ec4da9904e6f844b45de70cbbeed589e92179` |
| `libbrush_c.so` | `460eabef85e14685629e1887a1d48fa7beb207f6006fb836e2740c7fff39ae35` |

The build contains local paths, so yours will have another SHA-256. Put it and
the file size into `Splat.kt` to use it. All load segments are aligned to 16 KB.
It has not run on a 16 KB system; the result shows the page size of the phone.

## What the memory tells

ONNX Runtime has a block-wise path for the attention between pictures. It takes
that path only if it knows the size of the processor's second-level cache.
Otherwise memory grows with the square of the number of pictures. Highest
memory of the first network part on a computer:

| Pictures | Original, block-wise | Original, without it | block128, without it |
| ---: | ---: | ---: | ---: |
| 4 | 1.0 GB | 1.1 GB | 0.9 GB |
| 8 | 1.6 GB | 2.2 GB | 1.5 GB |
| 16 | 2.5 GB | 5.2 GB | 2.6 GB |
| 25 | 3.1 GB | killed with 7 GB free | 3.5 GB |

A Galaxy S24+ (SM-S926B, Android 17) with the original, all in one process:

| Pictures | Time | Highest memory (RSS) | Typical / largest difference |
| ---: | ---: | ---: | ---: |
| 4 | 3.5 s | 1065 MB | 0.425% / 6.857% |
| 8 | 7.3 s | 1821 MB | 0.262% / 6.053% |
| 16 | 18.9 s | 4516 MB | 0.213% / 11.503% |

It grows as on a computer without the block-wise path. The app
ended while comparing 25 pictures. Lack of memory is plausible but not confirmed.
The same phone with block128 (`f19aa846`, second part `7b8224c1`), processor only,
4 threads, two runs:

| Pictures | Time | Highest memory (RSS) | Typical / largest difference |
| ---: | ---: | ---: | ---: |
| 4 | 3.6 s, 5.1 s | 950 MB, 952 MB | 0.425% / 6.857% |
| 8 | 7.2 s, 8.6 s | 1305 MB, 1305 MB | 0.262% / 6.053% |
| 16 | 19.2 s, 24.7 s | 2286 MB, 2285 MB | 0.213% / 11.503% |
| 25 | 57.4 s, 57.2 s | 3235 MB, 3244 MB | 0.379% / 10.881% |

Android reported no heat in any run. This is one phone with simulated pictures.
It says nothing about other phones, long sessions or how good the walls are.

## Test it on a computer

The same code runs without a phone:

```sh
./gradlew :trial:testDebugUnitTest -PtrialNetworks=/folder/with/all/three/files
```

The tests require usable depth and print the difference. Without the property,
the three tests that need the files are skipped.
