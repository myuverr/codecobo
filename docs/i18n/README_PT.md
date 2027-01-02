# Codecobo

[English](../../README.md) | [Deutsch](README_DE.md) | [Español](README_ES.md) | [日本語](README_JA.md) | **Português** | [简体中文](README_ZH_HANS.md) | [繁體中文](README_ZH_HANT.md)

> Ajuste o áudio Bluetooth no Android, salve configurações por dispositivo e restaure-as automaticamente ao reconectar.

[![Android CI](https://github.com/myuverr/codecobo/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/myuverr/codecobo/actions/workflows/ci.yml) [![Android 13+](https://img.shields.io/badge/Android-13%2B-3DDC84?logo=android&logoColor=white)](#como-usar) [![MPL-2.0](https://img.shields.io/badge/License-MPL--2.0-blue)](../../LICENSE)

O Codecobo é uma ferramenta de código aberto para configurar o áudio Bluetooth de fones de ouvido e caixas de som com suporte a A2DP.

<p align="center">
  <img src="../screenshots/home.webp" width="270" alt="Tela inicial">
  <img src="../screenshots/lhdc-probe.webp" width="270" alt="Teste de taxas de bits LHDC">
  <img src="../screenshots/library.webp" width="270" alt="Biblioteca">
</p>

## Recursos

- Veja e ajuste o codec de áudio Bluetooth, a taxa de amostragem, a profundidade de bits e outros parâmetros.
- Ajuste a qualidade de reprodução do LDAC e do LHDC (V3/V4 e V5).
- Detecte e filtre automaticamente as taxas de bits LHDC disponíveis sem precisar testá-las uma por uma.
- Salve as configurações de áudio de cada dispositivo e restaure-as automaticamente ao reconectar.
- Desative automaticamente o volume absoluto nos dispositivos de áudio Bluetooth que você escolher.
- Confira as configurações de áudio atuais em uma notificação permanente.

## Download

[<img src="https://f-droid.org/badge/get-it-on.png" alt="Get it on F-Droid" height="80">](https://f-droid.org/packages/com.myuverr.codecobo/)
[<img src="https://raw.githubusercontent.com/Kunzisoft/Github-badge/main/get-it-on-github.png" alt="Get it on GitHub" height="80" title="Badge by flocke · CC BY-SA 3.0">](https://github.com/myuverr/codecobo/releases/latest)
[<img src="https://raw.githubusercontent.com/ImranR98/Obtainium/main/assets/graphics/badge_obtainium.png" alt="Get it on Obtainium" height="80">](https://apps.obtainium.imranr.dev/redirect?r=obtainium%3A%2F%2Fadd%2Fhttps%3A%2F%2Fgithub.com%2Fmyuverr%2Fcodecobo)

## Como usar

Requer Android 13 ou superior. Não precisa de root. O Shizuku só é necessário para desativar o volume absoluto. Com ele, também é possível associar dispositivos sem passar pela confirmação do sistema.

1. Conecte os fones de ouvido ou a caixa de som Bluetooth, abra o Codecobo e conceda a permissão quando solicitado.
2. Selecione o dispositivo, ajuste os parâmetros de áudio e toque em **Enviar alterações**.
3. Para recuperar essas configurações na próxima conexão, ative **Restaurar ao conectar** antes de enviar as alterações.

Em dispositivos que permitem ajustar a qualidade do LHDC, use o filtro ao lado da taxa de bits alvo para testar os níveis disponíveis. O áudio pode ser interrompido brevemente durante o teste.

## Compilar a partir do código-fonte

Para desenvolvimento e depuração, compile a versão Debug:

```sh
./gradlew assembleDebug
```

Para gerar o APK de Release:

```sh
./gradlew assembleRelease
```

## Licença

Licenciado sob a [MPL-2.0](../../LICENSE).
