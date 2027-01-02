# Codecobo

[English](../../README.md) | [Deutsch](README_DE.md) | **Español** | [日本語](README_JA.md) | [Português](README_PT.md) | [简体中文](README_ZH_HANS.md) | [繁體中文](README_ZH_HANT.md)

> Ajusta el audio Bluetooth en Android, guarda una configuración para cada dispositivo y restáurala al volver a conectarlo.

[![Android CI](https://github.com/myuverr/codecobo/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/myuverr/codecobo/actions/workflows/ci.yml) [![Android 13+](https://img.shields.io/badge/Android-13%2B-3DDC84?logo=android&logoColor=white)](#uso) [![MPL-2.0](https://img.shields.io/badge/License-MPL--2.0-blue)](../../LICENSE)

Codecobo es una herramienta de código abierto para configurar el audio Bluetooth de auriculares y altavoces compatibles con A2DP.

<p align="center">
  <img src="../screenshots/home.webp" width="270" alt="Inicio">
  <img src="../screenshots/lhdc-probe.webp" width="270" alt="Prueba de tasas de bits LHDC">
  <img src="../screenshots/library.webp" width="270" alt="Biblioteca">
</p>

## Funciones

- Consulta y ajusta el códec de audio Bluetooth, la frecuencia de muestreo, la profundidad de bits y otros parámetros.
- Ajusta la calidad de reproducción de LDAC y LHDC (V3/V4 y V5).
- Detecta y filtra automáticamente las tasas de bits LHDC disponibles sin tener que probarlas una por una.
- Guarda los ajustes de audio de cada dispositivo y restáuralos automáticamente al volver a conectarlo.
- Desactiva automáticamente el volumen absoluto en los dispositivos de audio Bluetooth que elijas.
- Consulta la configuración de audio actual en una notificación permanente.

## Descarga

[<img src="https://f-droid.org/badge/get-it-on.png" alt="Get it on F-Droid" height="80">](https://f-droid.org/packages/com.myuverr.codecobo/)
[<img src="https://raw.githubusercontent.com/Kunzisoft/Github-badge/main/get-it-on-github.png" alt="Get it on GitHub" height="80" title="Badge by flocke · CC BY-SA 3.0">](https://github.com/myuverr/codecobo/releases/latest)
[<img src="https://raw.githubusercontent.com/ImranR98/Obtainium/main/assets/graphics/badge_obtainium.png" alt="Get it on Obtainium" height="80">](https://apps.obtainium.imranr.dev/redirect?r=obtainium%3A%2F%2Fadd%2Fhttps%3A%2F%2Fgithub.com%2Fmyuverr%2Fcodecobo)

## Uso

Requiere Android 13 o posterior. No necesita acceso root. Shizuku solo es necesario para desactivar el volumen absoluto. También permite asociar dispositivos sin pasar por la confirmación del sistema.

1. Conecta los auriculares o el altavoz Bluetooth, abre Codecobo y concede el permiso cuando se te solicite.
2. Selecciona el dispositivo, ajusta los parámetros de audio y pulsa **Enviar cambios**.
3. Para recuperar la configuración la próxima vez que conectes el dispositivo, activa **Restaurar al conectar** antes de enviar los cambios.

Si el dispositivo permite ajustar la calidad de LHDC, usa el filtro junto a la tasa de bits objetivo para probar los niveles disponibles. El audio puede interrumpirse brevemente durante la prueba.

## Compilar desde el código fuente

Para desarrollo y depuración, compila la versión Debug:

```sh
./gradlew assembleDebug
```

Para generar el APK de Release:

```sh
./gradlew assembleRelease
```

## Licencia

Distribuido bajo la licencia [MPL-2.0](../../LICENSE).
