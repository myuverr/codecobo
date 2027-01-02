# Codecobo

[English](../../README.md) | [Deutsch](README_DE.md) | [Español](README_ES.md) | [日本語](README_JA.md) | [Português](README_PT.md) | [简体中文](README_ZH_HANS.md) | **繁體中文**

> 在 Android 上調整藍牙音訊參數，儲存裝置設定並在重新連線時自動還原。

[![Android CI](https://github.com/myuverr/codecobo/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/myuverr/codecobo/actions/workflows/ci.yml) [![Android 13+](https://img.shields.io/badge/Android-13%2B-3DDC84?logo=android&logoColor=white)](#使用) [![MPL-2.0](https://img.shields.io/badge/License-MPL--2.0-blue)](../../LICENSE)

Codecobo 是一款開源的藍牙音訊設定工具，適用於 A2DP 耳機和喇叭。

<p align="center">
  <img src="../screenshots/home.webp" width="270" alt="首頁">
  <img src="../screenshots/lhdc-probe.webp" width="270" alt="正在探測 LHDC 位元速率">
  <img src="../screenshots/library.webp" width="270" alt="設定庫">
</p>

## 功能

- 查看和調整藍牙音訊編解碼器、取樣率、位元深度等參數。
- 調整 LDAC 和 LHDC（V3/V4、V5）的播放品質。
- 自動探測並篩選可用的 LHDC 位元速率，不必手動逐一嘗試。
- 依裝置儲存音訊設定，並在重新連線時自動還原。
- 為指定的藍牙音訊裝置自動停用絕對音量。
- 透過常駐通知查看目前的音訊設定。

## 下載

[<img src="https://f-droid.org/badge/get-it-on.png" alt="Get it on F-Droid" height="80">](https://f-droid.org/packages/com.myuverr.codecobo/)
[<img src="https://raw.githubusercontent.com/Kunzisoft/Github-badge/main/get-it-on-github.png" alt="Get it on GitHub" height="80" title="Badge by flocke · CC BY-SA 3.0">](https://github.com/myuverr/codecobo/releases/latest)
[<img src="https://raw.githubusercontent.com/ImranR98/Obtainium/main/assets/graphics/badge_obtainium.png" alt="Get it on Obtainium" height="80">](https://apps.obtainium.imranr.dev/redirect?r=obtainium%3A%2F%2Fadd%2Fhttps%3A%2F%2Fgithub.com%2Fmyuverr%2Fcodecobo)

## 使用

需要 Android 13 或更新版本，無需 root。只有停用絕對音量時才需要 Shizuku。使用 Shizuku 也能略過關聯裝置時的系統確認對話框。

1. 連接藍牙耳機或喇叭，開啟 Codecobo 並依提示授權。
2. 選擇裝置，調整音訊參數後，點選 **送出變更**。
3. 若要在下次連線時自動還原設定，請在送出前開啟「連線時還原」。

若裝置支援調整 LHDC 品質，可使用目標位元速率旁的篩選按鈕探測可用檔位。探測期間音訊可能短暫中斷。

## 從原始碼建置

開發與偵錯時建置 Debug 版本：

```sh
./gradlew assembleDebug
```

建置 Release APK：

```sh
./gradlew assembleRelease
```

## 授權

本專案採用 [MPL-2.0](../../LICENSE) 授權條款。
