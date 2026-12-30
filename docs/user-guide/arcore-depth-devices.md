# ARCore Depth-compatible devices

Google's [official ARCore device list](https://developers.google.com/ar/devices?hl=en) identifies models that support the Depth API. This is **platform capability**, not a guarantee of successful Walk & Scan or accurate room mapping in WiFi Heatmap. Depth can be computed without a dedicated time-of-flight (ToF) sensor. ARCore support alone does not imply Depth support.

## Google's confirmed list

- [Download all confirmed regional rows (CSV)](depth-data/confirmed.csv).
- [Download ambiguous source entries (CSV)](depth-data/ambiguous.csv). These are not included in the confirmed list.
- [Snapshot date, source fingerprint and counts (JSON)](depth-data/snapshot.json).

Filter the CSV by region, manufacturer or exact model label. The snapshot contains every row with an explicit positive Depth flag in the Google Play and China tables, not a selection of flagship phones. Model labels can cover families or multiple variants; a row is not a unique SKU. Check any other source comments and the actual device variant. Devices in the China section use a different AR service distribution route; WiFi Heatmap has not validated that distribution or those devices.

Google Play devices must have originally shipped with the Play Store and meet Google's model-specific Android requirements. WiFi Heatmap independently requires Android 10 or later. An older model in the list may not meet the app's Android version requirement. The CSV retains source comments, including minimum OS or other restrictions; lack of a ToF note does not prove a sensor is absent.

The app never uses these snapshots as an allowlist. It checks ARCore availability and calls `Session.isDepthModeSupported(Config.DepthMode.AUTOMATIC)` at runtime. Even if the check succeeds, actual depth frames may be unavailable temporarily. Manual and imported plans do not require ARCore or Depth.

## Tested in WiFi Heatmap

No physical Depth walk has been recorded in this matrix yet. A device belongs here only after the [physical walk protocol](../walk-validation.md) is run and evidence is recorded. Do not equate an entry in Google's list with a successful app test.

| Exact device / variant | Android version | ARCore service version | App commit | Runtime Depth supported? | Valid depth images received? | Real walk result / evidence |
| --- | --- | --- | --- | --- | --- | --- |

Record failed and incomplete attempts as well as successes, link sanitized test evidence in [#23](https://github.com/datapagan1/wifi-heatmap/issues/23), and keep identifiers, SSIDs, private plans and raw captures out of public reports.

## Snapshot attribution and refresh

Source: Google, [ARCore supported devices](https://developers.google.com/ar/devices?hl=en), licensed under [Creative Commons Attribution 4.0](https://creativecommons.org/licenses/by/4.0/). The data has been adapted into filtered CSV tables with regional fields, source comments separated from the Depth flag, and ambiguous flags split out. The original source is authoritative; endorsement by Google is not implied. The snapshot data specifically retains CC BY 4.0 attribution, separate from the app's software license.

For maintainers: refresh manually, from the repository root, when Google's list changes. This is not a CI or app network dependency.

```sh
curl -fL 'https://developers.google.com/ar/devices?hl=en' -o /tmp/arcore-devices.html
python3 -m tools.maintenance.refresh_depth_devices /tmp/arcore-devices.html --date YYYY-MM-DD
```

Replace the date with the day the English HTML was retrieved. The script validates the two regional table headers and compares row counts against the previous snapshot, failing if the layout or counts change substantially or the number of ambiguous rows changes. Inspect the source and review the diff before explicitly accepting a count change with `--accept-count-change`. Unknown positive flags require a parser review, not automatic promotion. Verify any newly listed restrictions against Google's source. Commit the CSV/metadata diff through the normal review process.
