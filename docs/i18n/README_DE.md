# Codecobo

[English](../../README.md) | **Deutsch** | [Español](README_ES.md) | [日本語](README_JA.md) | [Português](README_PT.md) | [简体中文](README_ZH_HANS.md) | [繁體中文](README_ZH_HANT.md)

> Passe die Audioeinstellungen für Bluetooth unter Android an, speichere Konfigurationen pro Gerät und stelle sie beim erneuten Verbinden wieder her.

[![Android CI](https://github.com/myuverr/codecobo/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/myuverr/codecobo/actions/workflows/ci.yml) [![Android 13+](https://img.shields.io/badge/Android-13%2B-3DDC84?logo=android&logoColor=white)](#nutzung) [![MPL-2.0](https://img.shields.io/badge/License-MPL--2.0-blue)](../../LICENSE)

Codecobo ist ein Open-Source-Tool zur Konfiguration von Bluetooth-Audio für A2DP-Kopfhörer und -Lautsprecher.

<p align="center">
  <img src="../screenshots/home.webp" width="270" alt="Start">
  <img src="../screenshots/lhdc-probe.webp" width="270" alt="Test der LHDC-Bitraten">
  <img src="../screenshots/library.webp" width="270" alt="Bibliothek">
</p>

## Funktionen

- Bluetooth-Audiocodec, Abtastrate, Bittiefe und weitere Einstellungen anzeigen und anpassen.
- Wiedergabequalität für LDAC und LHDC (V3/V4 und V5) anpassen.
- Verfügbare LHDC-Bitraten testen und filtern, ohne jede Stufe von Hand durchzuprobieren.
- Audioeinstellungen pro Gerät speichern und beim erneuten Verbinden automatisch wiederherstellen.
- Die absolute Lautstärke für ausgewählte Bluetooth-Audiogeräte automatisch deaktivieren.
- Aktuelle Audioeinstellungen über eine dauerhafte Statusbenachrichtigung anzeigen.

## Download

[<img src="https://f-droid.org/badge/get-it-on.png" alt="Get it on F-Droid" height="80">](https://f-droid.org/packages/com.myuverr.codecobo/)
[<img src="https://raw.githubusercontent.com/Kunzisoft/Github-badge/main/get-it-on-github.png" alt="Get it on GitHub" height="80" title="Badge by flocke · CC BY-SA 3.0">](https://github.com/myuverr/codecobo/releases/latest)
[<img src="https://raw.githubusercontent.com/ImranR98/Obtainium/main/assets/graphics/badge_obtainium.png" alt="Get it on Obtainium" height="80">](https://apps.obtainium.imranr.dev/redirect?r=obtainium%3A%2F%2Fadd%2Fhttps%3A%2F%2Fgithub.com%2Fmyuverr%2Fcodecobo)

## Nutzung

Erfordert Android 13 oder neuer. Kein Root erforderlich. Shizuku wird nur zum Deaktivieren der absoluten Lautstärke benötigt. Außerdem lassen sich Geräte damit ohne die Bestätigungsabfrage des Systems verknüpfen.

1. Verbinde deine Bluetooth-Kopfhörer oder deinen Lautsprecher, öffne dann Codecobo und erlaube den Zugriff, wenn du dazu aufgefordert wirst.
2. Wähle dein Gerät aus, passe die Audioeinstellungen an und übernimm deine Änderungen.
3. Um diese Einstellungen beim nächsten Verbinden des Geräts wiederherzustellen, aktiviere vor dem Übernehmen **Beim Verbinden wiederherstellen**.

Bei Geräten mit LHDC-Qualitätssteuerung kannst du neben der Zielbitrate den Filter verwenden, um die verfügbaren Stufen zu testen. Während des Tests kann der Ton kurz aussetzen.

## Aus dem Quellcode bauen

Baue eine Debug-Version für Entwicklung und Fehlersuche:

```sh
./gradlew assembleDebug
```

Baue eine Release-APK:

```sh
./gradlew assembleRelease
```

## Lizenz

Lizenziert unter der [MPL-2.0](../../LICENSE).
