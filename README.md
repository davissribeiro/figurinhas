# Figurinhas v0.7

App Android sem anúncios para criar figurinhas de WhatsApp.

## Novidades da v0.7 (transição para troca segura de chave)
- Novo botão **Backup** na tela inicial para **exportar** e **restaurar** um arquivo `.zip` completo com todos os pacotes, figurinhas, pasta `Figurinhas soltas`, `tray.png` e histórico de importação da pasta do WhatsApp
- Assinatura do APK migrada para variáveis de ambiente (`ANDROID_KEYSTORE_PATH`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS` e `ANDROID_KEY_PASSWORD`) e GitHub Actions Secrets (`ANDROID_KEYSTORE_BASE64` + 3 segredos acima)
- Remoção de `app/figurinhas.jks` do repositório e da senha fixa em `app/build.gradle`

> **Atenção (troca de assinatura):** esta versão `v0.7` ainda é assinada temporariamente com a chave anterior apenas para permitir atualizar por cima do app instalado e **exportar o backup dos seus pacotes**. Depois de salvar o `.zip`, os secrets serão rotacionados para uma nova keystore dedicada.

## Compilar e assinar
No CI (`.github/workflows/build.yml`), os 4 secrets `ANDROID_KEYSTORE_*` são obrigatórios. Sem `ANDROID_KEYSTORE_PATH` definido localmente, `gradle :app:assembleRelease` gera um APK *unsigned* apenas para validar a compilação.

