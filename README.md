# WiFi Heatmap

Survey connected Wi-Fi on Android 10 or later. Each property can have multiple floors, and each floor can have multiple surveys. Plans, scans and readings are stored in the app's private storage. Uninstalling clears that data.

## Start a survey

1. Choose **New survey**, name the property and floor, then choose a starting mode.
   - **Walk & Scan** uses ARCore. Aim at a textured floor, move slowly and look around the room. Keep paths clear. Only walk where safe. Finish to save. Orange walls are estimates and can include furniture. Use **Edit** to correct them.
   - **Import** accepts a JPEG, PNG, or one PDF page. Under **Edit → Scale**, tap two known points and enter their actual distance. Trace walls if they should affect interpolation.
   - **Draw** creates a grid. Tap opposite corners for a room, or two endpoints for a wall. Tap a wall for a 90 cm door. Snap spacing is 25 cm. Pinch to zoom, drag to pan, and tap **Fit** to recenter.
2. On the **Survey** tab, tap your position, then **Measure**. Stay still until sampling ends. For an AR walk on a calibrated plan, select two landmarks at least 75 cm apart, then stand at each in order. A walk on an already measured floor starts a separate survey.
3. Choose **Layers** to switch metrics or change overlay opacity. Yellow is better and purple is worse. Dots are readings. Colored areas between dots are inverse-distance estimates. Blank areas have no estimate. Untraced walls in an image cannot block estimates.
4. **Details** contains survey history, statistics and exports. Start another survey there after moving your router. Scale calibration affects all readings on a floor and is locked after depth geometry is saved.

## Data and accuracy

- AR is optional. Camera frames are used for tracking and are not recorded. Depth capture requires ARCore Depth support and a detected floor. The scanner downsamples the first 180,000 occupied voxels, then fits wall segments using vertical columns and RANSAC. The result is approximate. Drift, low light and reflective surfaces can affect alignment. Finish a walk before closing the app.
- RSSI is the latest reading Android supplies for the connected Wi-Fi network. During a walk the app polls once per second. Android may repeat cached values. Link speed is the Wi-Fi negotiation rate. Throughput is measured separately.
- Ping uses three ICMP probes to the IPv4 gateway or configured host. Android 17+ may require local network access. Unavailable probes leave gaps. A router may ignore ICMP even when Wi-Fi works. A custom host may send traffic outside the home.
- Network identifiers are off by default. Enabling them requests location permission for BSSID access. Android can still redact it. Toggle identifiers off to exclude BSSID and destinations from CSV.
- **Speed test** runs only with consent. It measures the full internet path, using [M-Lab NDT7](https://www.measurementlab.net/tests/ndt/) by default. M-Lab retains and publishes measurement data including the public IP address. Review [its privacy policy](https://www.measurementlab.net/privacy/). Settings accept an alternative TLS NDT7 hostname serving the standard download and upload paths without discovery. Caps are per direction and exclude overhead and in-flight traffic. Short capped runs can underestimate high speeds. The app does not collect continuous ping during throughput tests.
- PNG includes the selected layer and legend. CSV times are Unix milliseconds. Both PLY files use the same local coordinates in meters with Z up. Unknown heights are projected to zero. Wi-Fi PLY includes RSSI and RGB. Geometry PLY is available only after depth capture. Treat exported files as private.

## Build and test

Use JDK 21, the Android SDK platform 37.0, Build Tools 36.0.0, platform-tools, and NDK 29.0.14206865. Set ANDROID_HOME or configure the SDK in Android Studio. Use the included Gradle wrapper.

```sh
./gradlew assembleDebug testDebugUnitTest lintDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
./gradlew connectedDebugAndroidTest
```

Local tests use Robolectric native graphics and require Maven Central on the first run. The instrumented test checks the packaged JNI wall detector. The detector also has a standalone host test.

```sh
g++ -std=c++17 app/src/main/jni/walls.cpp app/src/test/cpp/walls_test.cpp -o /tmp/walls-test
/tmp/walls-test
```

For physical validation, measure a room and compare scanned wall lengths against a tape measure. Target less than 10% error in good lighting. Check camera denial, relocalization, Wi-Fi disconnection and roaming. Verify PLY alignment in a point cloud viewer and compare ping and throughput to independent measurements on the same connection. Emulators cannot establish sensor or radio accuracy.
