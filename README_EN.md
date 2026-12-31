# Taicang English Auto Player

[中文说明](./README.md)

An offline, schedule-driven Android audio player for family English listening, developed by 太仓研究生 and released under the MIT License.

## Features

- Recursive folder scanning (including subdirectories) in natural order, supporting internal storage and SD cards
- MP3 / M4A / AAC / WAV / FLAC / OGG / Opus / AMR / MP4 / MKA and other common formats
- Multiple weekly playback windows (any weekdays, non-overnight) sharing one playlist, with automatic start and pause
- Sequential loop / repeat one / shuffle modes, seek bar, previous/next and playlist dialog
- Resume from the last saved position; unplayable files are skipped with a clear message
- Foreground service, media-style notification and partial wake lock for screen-off playback; a watchdog repairs alarms dropped by vendor battery optimizers
- Chinese / English UI

## Reliability notes (Huawei / Honor HarmonyOS)

Open Settings → Background reliability and enable exact alarms, notifications, battery optimization exemption, and autostart / background activity. Avoid "Clear all" from the recent-tasks panel and turn off power-saving mode, otherwise the foreground service and scheduled alarms are removed by the system.

## Build

```bash
./gradlew assembleDebug
```

`minSdk 26`, `targetSdk 34`, application ID `com.example.timedmusicplayer`. Settings are stored in `music_service_prefs` and survive in-place upgrades.

## Third-party dependencies

AndroidX, Material Components and Media3 ExoPlayer are licensed under Apache-2.0.

## License

[MIT License](./LICENSE)
