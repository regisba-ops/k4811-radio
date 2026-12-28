# RegisCar Rádio com Logomarcas (Lelong LE-6321 / K4811 NWD)

Aplicativo próprio de **Rádio FM/AM** em código aberto para centrais multimídia **Android 10 K4811 NWD (Lelong LE-6321)**, conectado diretamente ao sintonizador nativo de hardware (`com.nwd.radio.service.RadioFeature`) e integrado ao **[RegisCar Launcher](https://github.com/regisba-ops/regiscar-launcher)**.

## Principais Recursos (v1.1.1)

- **Logomarcas Automáticas das Emissoras:** baixa automaticamente a foto/logomarca da rádio pela internet (com cache local em `/sdcard/K4811/radio/`).
- **Busca Automática de Estações:** varredura automática das rádios disponíveis na região adicionando as estações encontradas com suas logomarcas.
- **Sintonia Direta no Hardware K4811:** comunicação AIDL nativa com o módulo de rádio FM/AM e alternância automática da fonte de áudio (`extra_source_id = 4` + unmute) para garantir som imediato mesmo após usar Spotify ou YouTube.
- **Favoritos Sincronizados:** salva a lista de estações em `/sdcard/K4811/radio/radio.config.json`, lida também pelo widget de rádio do **RegisCar Launcher**.

## Instalação

1. Baixe o arquivo `K4811-Radio-Logos-v1.1.1.apk` na aba **[Releases](https://github.com/regisba-ops/k4811-radio/releases)**.
2. Instale diretamente na central multimídia K4811.

## Compilação Local (Windows + PowerShell)

```powershell
powershell -ExecutionPolicy Bypass -File ".\build_apk.ps1"
```

> **Segurança:** A chave privada (`k4811_radio.jks`) nunca é incluída no repositório GitHub (listada no `.gitignore`).

## Licença (Código Aberto)

Este projeto é distribuído sob a licença **[MIT](LICENSE)**.
