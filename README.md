# Codecobo

**English** | [Deutsch](docs/i18n/README_DE.md) | [Español](docs/i18n/README_ES.md) | [日本語](docs/i18n/README_JA.md) | [Português](docs/i18n/README_PT.md) | [简体中文](docs/i18n/README_ZH_HANS.md) | [繁體中文](docs/i18n/README_ZH_HANT.md)

> Adjust Bluetooth audio settings on Android, save per-device configurations, and restore them on reconnect.

[![Android CI](https://github.com/myuverr/codecobo/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/myuverr/codecobo/actions/workflows/ci.yml) [![Android 13+](https://img.shields.io/badge/Android-13%2B-3DDC84?logo=android&logoColor=white)](#usage) [![MPL-2.0](https://img.shields.io/badge/License-MPL--2.0-blue)](LICENSE)

Codecobo is an open-source Bluetooth audio configuration tool for A2DP headphones and speakers.

<p align="center">
  <img src="docs/screenshots/home.webp" width="270" alt="Home">
  <img src="docs/screenshots/lhdc-probe.webp" width="270" alt="Testing LHDC bitrates">
  <img src="docs/screenshots/library.webp" width="270" alt="Library">
</p>

## Features

- View and adjust the Bluetooth audio codec, sample rate, bit depth, and other settings.
- Adjust playback quality for LDAC and LHDC (V3/V4 and V5).
- Test and filter available LHDC bitrates without trying each level by hand.
- Save audio settings per device and restore them automatically on reconnect.
- Automatically disable absolute volume for selected Bluetooth audio devices.
- Check the current audio settings through a persistent notification.

## Download

[<img src="https://f-droid.org/badge/get-it-on.png" alt="Get it on F-Droid" height="80">](https://f-droid.org/packages/com.myuverr.codecobo/)
[<img src="https://raw.githubusercontent.com/Kunzisoft/Github-badge/main/get-it-on-github.png" alt="Get it on GitHub" height="80" title="Badge by flocke · CC BY-SA 3.0">](https://github.com/myuverr/codecobo/releases/latest)
[<img src="https://raw.githubusercontent.com/ImranR98/Obtainium/main/assets/graphics/badge_obtainium.png" alt="Get it on Obtainium" height="80">](https://apps.obtainium.imranr.dev/redirect?r=obtainium%3A%2F%2Fadd%2Fhttps%3A%2F%2Fgithub.com%2Fmyuverr%2Fcodecobo)

## Usage

Requires Android 13 or later. No root needed. Shizuku is required only for disabling absolute volume. It also allows device association without the system confirmation prompt.

1. Connect your Bluetooth headphones or speaker, then open Codecobo and grant access when prompted.
2. Select your device, adjust the audio settings, and submit your changes.
3. To restore these settings the next time the device connects, turn on **Restore on connection** before submitting.

On devices with LHDC quality controls, use the filter next to the target bitrate to test available levels. Audio may briefly cut out during the test.

## Build from source

Build a Debug version for development and debugging:

```sh
./gradlew assembleDebug
```

Build a Release APK:

```sh
./gradlew assembleRelease
```

## License

Licensed under the [MPL-2.0](LICENSE).
