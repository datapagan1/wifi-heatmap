# Immutable IMU replay for trajectory research

[Android SensorEvent](https://developer.android.com/reference/android/hardware/SensorEvent)
defines the sensor timestamp in the elapsed-real-time nanosecond time base,
and the device-default axes, independent of screen rotation. The capture
format stores both native sensor and acquisition timestamps and the actual
values, including the native bias estimate where available. A calibrated
stream and its uncalibrated counterpart are **alternatives**, not independent
measurements.

On an inactive private recording, select exactly one acceleration and one
angular-rate source:

```sh
python3 tools/capture_imu_replay.py ./recording ./imu-index.jsonl \
  --accel accelerometer --gyro gyroscope
# Alternative, only if actually recorded:
python3 tools/capture_imu_replay.py ./recording ./imu-raw-index.jsonl \
  --accel accelerometer_uncalibrated --gyro gyroscope_uncalibrated
```

The standard-library indexer validates the recording with the existing
capture reader, streams the accepted prefixes in native file order, and
merges by Android native sensor time without interpolation or a synthetic
synchronous pair. The JSONL index references each original row by source,
ID, byte offset and length; it does not duplicate its sensor values.
The header fingerprints the exact selected streams and capture metadata,
including interrupted tails. No raw image, Wi-Fi identifiers or pose
payload is exported or copied. The source must remain unchanged, and the
index is private, not an automatic upload.

Records predating the campaign or bearing a native timestamp later than
their acquisition are excluded as clock anomalies, without silent offset
correction; repeated/decreasing native times are excluded rather than
reordered. A gap above `--max-gap-ns` (default 100 ms), or a rejected
record, starts a new continuity epoch in that sensor's accepted sequence.
The first sample in each epoch carries `break_before`. Downstream motion
integration must require continuity in **both** streams and restrict
integration to their verified overlapping observed interval, not bridge
epoch boundaries or fill unknown samples. The interval in the summary is
only the overlap of first/last accepted sensor timestamps, not proof of
continuous coverage. Missing/unavailable selected sources fail rather than
falling back; disjoint valid streams can be indexed but have no usable
overlap. Routine terminal output is counts only.

The encoded native values are unchanged. No gravity removal, bias
subtraction, frame rotation, camera association, clock calibration or
pose estimation is performed. Android exposes calibrated and uncalibrated
values with different semantics; use one appropriate model of noise/bias.
Do not collapse these into independent repeated measurements. The device
IMU frame is not assumed to be the camera optical frame, and the AR frame
clock is not inferred from arrival time. Verify camera/IMU extrinsics
(including lever arm), clock relation and initialization before any
visual-inertial filter. ARCore itself already fuses visual and inertial
observations; feeding the same IMU back with ARCore pose as an independent
measurement would be overconfident.

This is a prerequisite for ESKF/UKF or preintegration experiments, not
evidence of reduced drift. Preserve the original trajectory and use
independent measurement constraints in the controlled benchmark.
