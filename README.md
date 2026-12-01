# Figurinhas v0.1

App Android sem anúncios para criar figurinhas de WhatsApp: recortar fotos, colocar texto e adicionar o pacote ao WhatsApp.

## Como gerar o APK
1. Crie um repositório novo no GitHub e suba todo o conteúdo deste zip, inclusive a pasta `.github`.
2. Abra a aba **Actions** › **Gerar APK**. A compilação roda sozinha a cada push na `main` (ou use *Run workflow*).
3. Quando terminar, baixe o artefato **figurinhas-apk** e instale o `app-release.apk` no celular.

## Estrutura
- `app/src/main/assets/index.html`: telas e editor (HTML/JS)
- `app/src/main/java/.../MainActivity.java`: WebView, ponte JS, seletor de fotos, "Compartilhar", botão do WhatsApp
- `app/src/main/java/.../PackStore.java`: salva pacotes e converte para WebP 512×512 ≤ 100 KB, ícone 96×96
- `app/src/main/java/.../StickerContentProvider.java`: contrato que o WhatsApp lê
- `app/figurinhas.jks`: chave fixa, para cada APK novo atualizar o anterior sem apagar os pacotes
