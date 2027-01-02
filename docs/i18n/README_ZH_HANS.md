# Codecobo

[English](../../README.md) | [Deutsch](README_DE.md) | [Español](README_ES.md) | [日本語](README_JA.md) | [Português](README_PT.md) | **简体中文** | [繁體中文](README_ZH_HANT.md)

> 在 Android 上调整蓝牙音频参数，保存设备配置并在重连时自动恢复。

[![Android CI](https://github.com/myuverr/codecobo/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/myuverr/codecobo/actions/workflows/ci.yml) [![Android 13+](https://img.shields.io/badge/Android-13%2B-3DDC84?logo=android&logoColor=white)](#使用) [![MPL-2.0](https://img.shields.io/badge/License-MPL--2.0-blue)](../../LICENSE)

Codecobo 是一款开源的蓝牙音频配置工具，适用于 A2DP 耳机和音箱。

<p align="center">
  <img src="../screenshots/home.webp" width="270" alt="首页">
  <img src="../screenshots/lhdc-probe.webp" width="270" alt="正在探测 LHDC 码率">
  <img src="../screenshots/library.webp" width="270" alt="配置库">
</p>

## 功能

- 查看和调整蓝牙音频编码、采样率、位深等参数。
- 调整 LDAC 和 LHDC（V3/V4、V5）的播放质量。
- 自动探测并筛选可用的 LHDC 码率，避免手动逐档试错。
- 按设备保存音频配置，并在重新连接时自动恢复。
- 为指定蓝牙音频设备自动停用绝对音量。
- 通过常驻通知查看当前音频配置。

## 下载

[<img src="https://f-droid.org/badge/get-it-on.png" alt="Get it on F-Droid" height="80">](https://f-droid.org/packages/com.myuverr.codecobo/)
[<img src="https://raw.githubusercontent.com/Kunzisoft/Github-badge/main/get-it-on-github.png" alt="Get it on GitHub" height="80" title="Badge by flocke · CC BY-SA 3.0">](https://github.com/myuverr/codecobo/releases/latest)
[<img src="https://raw.githubusercontent.com/ImranR98/Obtainium/main/assets/graphics/badge_obtainium.png" alt="Get it on Obtainium" height="80">](https://apps.obtainium.imranr.dev/redirect?r=obtainium%3A%2F%2Fadd%2Fhttps%3A%2F%2Fgithub.com%2Fmyuverr%2Fcodecobo)

## 使用

需要 Android 13 或更高版本，无需 root。仅停用绝对音量需要 Shizuku。使用 Shizuku 也可以跳过设备关联时的系统确认弹窗。

1. 连接蓝牙耳机或音箱，打开 Codecobo 并按提示授权。
2. 选择设备，调整音频参数并提交配置。
3. 如需在下次连接时自动恢复配置，在提交前开启「连接时自动恢复」。

对于支持 LHDC 质量调整的设备，可通过目标码率旁的筛选按钮探测可用档位。探测期间音频可能短暂中断。

## 从源码构建

开发和调试时构建 Debug 版本：

```sh
./gradlew assembleDebug
```

构建 Release APK：

```sh
./gradlew assembleRelease
```

## 许可证

本项目采用 [MPL-2.0](../../LICENSE) 许可证。
