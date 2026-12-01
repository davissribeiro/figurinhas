# Figurinhas v0.2

App Android sem anúncios para criar figurinhas de WhatsApp.

## Novidades da v0.2
- Recorte automático do fundo (ML Kit, roda no aparelho), com Borracha, Restaurar e Desfazer para ajustes
- Pacotes animados: figurinhas feitas de vídeo (trecho de 1 a 6 s, ajuste automático para 500 KB)
- "Compartilhar > Figurinhas" também aceita vídeos

## Atualizar o repositório
Suba os arquivos deste zip por cima dos atuais. A chave `app/figurinhas.jks` NÃO vem neste zip:
mantenha a que já está no repositório (é ela que permite instalar por cima sem perder os pacotes).
O workflow `.github/workflows/build.yml` não mudou.

## Estrutura
- `app/src/main/assets/index.html`: telas, editor e montagem do WebP animado (HTML/JS)
- `app/src/main/java/.../MainActivity.java`: WebView, ponte JS, seletor de foto/vídeo, compartilhar, recorte automático, WhatsApp
- `app/src/main/java/.../PackStore.java`: pacotes (parados/animados), WebP 512×512, ícone 96×96
- `app/src/main/java/.../StickerContentProvider.java`: contrato lido pelo WhatsApp
