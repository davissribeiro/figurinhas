# Figurinhas v0.8

App Android sem anúncios para criar figurinhas de WhatsApp.

## Novidades da v0.8
- Assinatura definitiva migrada para nova keystore dedicada (fora do repositório, gerenciada via GitHub Actions Secrets)
- Backup e restauração completa (`.zip`) pela opção **Backup** na tela inicial: salva todos os pacotes, figurinhas, pasta `Figurinhas soltas`, `tray.png` e histórico de importação da pasta do WhatsApp

> **Nota para quem usava `v0.7` ou anterior:** como a chave de assinatura mudou definitivamente na `v0.8`, faça **Backup › Exportar backup (.zip)** na `v0.7`, desinstale o app antigo uma única vez, instale a `v0.8` e use **Backup › Restaurar backup (.zip)**. A partir da `v0.8`, todas as próximas versões instalam por cima normalmente.

## Compilar e assinar
No CI (`.github/workflows/build.yml`), os 4 secrets `ANDROID_KEYSTORE_*` são obrigatórios (`ANDROID_KEYSTORE_BASE64`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS` e `ANDROID_KEY_PASSWORD`). Sem `ANDROID_KEYSTORE_PATH` definido localmente, `gradle :app:assembleRelease` gera um APK *unsigned* apenas para validar a compilação.

