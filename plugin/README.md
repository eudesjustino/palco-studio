# Palco Studio — Plugin do navegador (Fila do YouTube)

Extensão para **Chrome e Edge** (e outros navegadores Chromium, como Brave) que liga o
YouTube ao Palco Studio. É um subprojeto deste repositório: fica em `plugin/`, não tem
dependências externas nem etapa de compilação, e é distribuído junto com o aplicativo
(`plugin/` ao lado do executável e `dist/plugin/PalcoStudio-Plugin-1.2.2.zip`).

## O que faz

- **Adicionar à fila pelo YouTube**: na página de um vídeo aparece o botão
  **“Adicionar à fila”** ao lado de curtir/compartilhar (nos Shorts, um botão flutuante).
  Um clique coloca o vídeo no fim da fila do Palco Studio. O botão mostra o estado:
  `Adicionar à fila` → `Enviando...` → `Na fila do Palco` (ou `Palco Studio não está aberto`).
- **Ver e remover pelo ícone do plugin**: o popup mostra o vídeo aberto na aba atual
  (com botão para adicionar) e a lista dos **vídeos do YouTube que estão na fila**, com
  botão de remover em cada um. O número no ícone indica quantos vídeos do YouTube estão
  na fila.
- **Atalho de teclado**: `Alt+Shift+P` adiciona o vídeo da aba ativa sem abrir o popup.
- **Arquivos do computador não aparecem no plugin** — a lista do popup mostra só os
  vídeos do YouTube. Itens de arquivo local continuam visíveis apenas na tela **Fila** do app.
- **Remover pelo plugin tem a mesma regra da tela Fila**: o item sai da fila e, se tinha
  sido baixado, o arquivo baixado também é apagado.
- **Tela de “fora do ar”**: se o Palco Studio não estiver aberto (ou a conexão cair), o
  popup mostra uma tela amigável — **“Palco Studio está fora do ar”** — com o que fazer
  (abrir o app, esperar a tela principal, tentar de novo), o botão **Tentar de novo** e
  reconexão automática a cada 2,5 s. Ao voltar a conexão, avisa “Palco Studio conectado”.

O download continua sendo feito **somente pela tela Fila** do aplicativo — o plugin apenas
monta a fila.

## Requisitos

- Palco Studio **1.2.2 ou superior** aberto neste computador (o plugin precisa do app
  rodando para conversar com ele).
- Chrome 110+ ou Edge 110+ (Manifest V3).

## Instalação (Chrome ou Edge)

1. Extraia o pacote do Palco Studio. A pasta `plugin` já vem ao lado do executável
   (no ZIP de código-fonte, ela fica na raiz do projeto). Também é possível usar o
   arquivo `dist/plugin/PalcoStudio-Plugin-1.2.2.zip`: descompacte-o numa pasta sua.
2. Abra `chrome://extensions` (ou `edge://extensions`) e ligue o **Modo do desenvolvedor**.
3. Clique em **Carregar sem compactação** e escolha a pasta `plugin`.
4. Fixe o ícone do Palco Studio na barra do navegador (ícone de peça → “Fixar”).
5. Abra o Palco Studio e depois um vídeo no YouTube.

Dica: dentro do app, em **Administração → Plugin do navegador**, há o botão
**Abrir pasta do plugin** e o status do servidor local.

## Como o plugin fala com o app

O aplicativo sobe um servidor HTTP **somente em `127.0.0.1`** (loopback), na porta
**47810** por padrão (se estiver ocupada, tenta as 9 seguintes; o plugin procura sozinho).
Pode ser desligado em **Administração → Plugin do navegador → Servidor local do plugin**.

| Método | Rota | Corpo | Resposta |
|---|---|---|---|
| GET | `/api/v1/ping` | — | `{ok, app, version, api, port, queue, youtube}` |
| GET | `/api/v1/queue` | — | `{ok, items:[{id, title, label, displayTitle, channel, durationSeconds, url, thumbnailUrl, live, local, downloaded}]}` |
| POST | `/api/v1/queue` | `{"url":"https://youtu.be/..."}` ou `{"videoId":"..."}` (opcional `"title"` = título personalizado) | `201 {ok, added:true, item}` · `200 {ok, added:false, already:true, item}` · `400 {ok:false, error}` |
| DELETE | `/api/v1/queue/{videoId}` ou `/api/v1/queue?id=...` | — | `200 {ok, removed:true, deletedFile, item}` · `404 {ok:false, error:"not_in_queue"}` |

- Título e canal vêm do **oEmbed** do YouTube (rápido, sem yt-dlp, sem cookies); se o
  oEmbed não responder, o item entra com título mínimo e miniatura e pode ser renomeado no app.
- Só são aceitas origens de extensões (`chrome-extension://`, `moz-extension://`) e
  programas locais (sem `Origin`); páginas da internet recebem `403`.
- `POST` exige `Content-Type: application/json`.

## Arquivos

```
plugin/
├── manifest.json     Manifest V3 (permissões: storage, tabs; host: 127.0.0.1)
├── background.js     service worker: descobre a porta do app e chama a API; badge do ícone
├── content.js        botão “Adicionar à fila” na página do vídeo (watch, shorts, live, embed)
├── content.css       estilo do botão (pill no padrão do YouTube + flutuante nos Shorts)
├── popup.html/.css/.js  popup: vídeo atual, lista da fila, remover, estado da conexão
├── icons/            ícones 16, 32, 48 e 128 px (os mesmos do app)
├── LEIA-ME.txt       instruções curtas para o usuário final
├── build.sh          gera dist/plugin/PalcoStudio-Plugin-<versão>.zip e copia a pasta para os pacotes
└── package.json      metadados e scripts (check/build)
```

## Desenvolvimento

```bash
cd plugin
npm run check     # node --check nos três scripts
npm run build     # gera dist/plugin/PalcoStudio-Plugin-1.2.2.zip e atualiza dist/*/plugin/
```

Testes feitos no sandbox com Chromium real (Playwright, extensão carregada com
`--load-extension`): botão injetado na página do YouTube e mudança de estado ao clicar;
popup listando a fila (só YouTube), removendo item, apagando o arquivo baixado e
mostrando “Palco fechado” com o app encerrado; troca de porta quando a 47810 está ocupada.
