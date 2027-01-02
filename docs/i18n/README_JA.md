# Codecobo

[English](../../README.md) | [Deutsch](README_DE.md) | [Español](README_ES.md) | **日本語** | [Português](README_PT.md) | [简体中文](README_ZH_HANS.md) | [繁體中文](README_ZH_HANT.md)

> Android の Bluetooth オーディオ設定を調整し、デバイスごとに保存して再接続時に自動復元。

[![Android CI](https://github.com/myuverr/codecobo/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/myuverr/codecobo/actions/workflows/ci.yml) [![Android 13+](https://img.shields.io/badge/Android-13%2B-3DDC84?logo=android&logoColor=white)](#使い方) [![MPL-2.0](https://img.shields.io/badge/License-MPL--2.0-blue)](../../LICENSE)

Codecobo は、A2DP 対応のヘッドホンやスピーカーの Bluetooth オーディオ設定を変更できるオープンソースのアプリです。

<p align="center">
  <img src="../screenshots/home.webp" width="270" alt="ホーム">
  <img src="../screenshots/lhdc-probe.webp" width="270" alt="LHDC ビットレートのテスト">
  <img src="../screenshots/library.webp" width="270" alt="ライブラリ">
</p>

## 機能

- Bluetooth オーディオのコーデック、サンプルレート、ビット深度などを確認・変更。
- LDAC と LHDC（V3/V4、V5）の再生品質を調整。
- 利用できる LHDC ビットレートを自動で検出して絞り込み、一つずつ手動で試す手間を削減。
- デバイスごとにオーディオ設定を保存し、再接続時に自動で復元。
- 選んだ Bluetooth オーディオ機器の絶対音量を自動で無効化。
- 常駐通知で現在のオーディオ設定を確認。

## ダウンロード

[<img src="https://f-droid.org/badge/get-it-on.png" alt="Get it on F-Droid" height="80">](https://f-droid.org/packages/com.myuverr.codecobo/)
[<img src="https://raw.githubusercontent.com/Kunzisoft/Github-badge/main/get-it-on-github.png" alt="Get it on GitHub" height="80" title="Badge by flocke · CC BY-SA 3.0">](https://github.com/myuverr/codecobo/releases/latest)
[<img src="https://raw.githubusercontent.com/ImranR98/Obtainium/main/assets/graphics/badge_obtainium.png" alt="Get it on Obtainium" height="80">](https://apps.obtainium.imranr.dev/redirect?r=obtainium%3A%2F%2Fadd%2Fhttps%3A%2F%2Fgithub.com%2Fmyuverr%2Fcodecobo)

## 使い方

Android 13 以降に対応。root 権限は不要です。Shizuku が必要なのは絶対音量を無効にするときだけです。Shizuku を使うと、デバイスの関連付け時にシステムの確認ダイアログを省略できます。

1. Bluetooth ヘッドホンやスピーカーを接続し、Codecobo を開いて、求められた権限を許可します。
2. デバイスを選び、オーディオ設定を調整して **変更を送信** をタップします。
3. 次回の接続時に設定を復元するには、変更を送信する前に **接続時に復元** をオンにします。

LHDC の品質を調整できるデバイスでは、目標ビットレートの横にある絞り込みボタンから、利用できる段階をテストできます。テスト中は音が一時的に途切れることがあります。

## ソースからビルド

開発やデバッグ用の Debug 版をビルド：

```sh
./gradlew assembleDebug
```

Release APK をビルド：

```sh
./gradlew assembleRelease
```

## ライセンス

[MPL-2.0](../../LICENSE) ライセンスで公開しています。
