# Arquitetura do Palco Studio (v1.0.0)

Documento técnico da aplicação: camadas, responsabilidades, fluxos principais, decisões de projeto (SOLID e padrões) e formato dos dados persistidos.

## 1. Visão geral

O Palco Studio é um aplicativo desktop JavaFX 21 dividido em uma **camada de domínio/serviços** independente da UI e uma **camada de apresentação** (views JavaFX). A composição das dependências é feita em um único ponto (`AppContext`), por injeção manual via construtor — sem reflexão, sem framework de DI — o que mantém o grafo explícito e os serviços testáveis com dublês.

```
┌──────────────────────────────── UI (JavaFX) ────────────────────────────────┐
│ MainWindow (shell, navegação, header, modais, toasts, status)              │
│ SearchView · QueueView · PlayerView ("Ao vivo") · AdminView                │
│ PreviewModal (prévia flutuante) · SeekBar · VideoCard · ToggleSwitch       │
│ ShowWindow (janela fullscreen sem controles)                               │
└───────────────▲──────────────────────────────────────────────▲─────────────┘
                │ JavaFX Properties / Observables               │ chamadas
┌───────────────┴──────────────── AppContext ───────────────────┴─────────────┐
│ SearchService   PlaybackService   DownloadService   PlaylistService        │
│ ThumbnailService   SettingsStore   YtDlp   VlcEngine   YouTubeMetadata     │
│ QueueStore (queue.json)      LocalApiServer (127.0.0.1:47810, plugin)      │
└───────▲──────────────────▲────────────────────▲──────────────────▲─────────┘
        ▲  plugin do navegador (plugin/, MV3) ── HTTP JSON ──┘  (fora do app)
        │ portas           │                      │                  │
 SearchProvider   StreamResolver   DownloadService   SettingsStore
 (InnerTube/YtDlp)     (YtDlpStreamResolver)
```

Pacotes (`src/main/java/br/com/palco`):

| Pacote | Responsabilidade |
|---|---|
| `Launcher`, `PalcoApp` | Entrada (não estende `Application` para funcionar antes do toolkit), fontes, ícone, tamanho/posição da janela, shutdown ordenado. |
| `AppContext` | Cria e conecta todos os serviços (inclui `QueueStore` e `LocalApiServer`); restaura a fila; salva configurações (e aplica `applyPluginSettings`); `close()` grava a fila, para o servidor local e libera players. |
| `core` | `AppInfo` (nome, versão, tagline, organização IASD, autor, e-mail — usado nos créditos e no rótulo de versão), `AppPaths` (diretórios e modelo; `queueFile()`), `AppSettings` (preferências + `validate()`; `pluginEnabled`, `pluginPort`), `SettingsStore` (JSON atômico), `ProcessRunner`/`ProcessResult` (execução de processos com timeout e leitura assíncrona). |
| `domain` | Modelos: `Video` (inclui `label` de título personalizado e `localPath` de arquivo do computador), `SearchOutcome` (página de resultados), `DownloadRecord`, `DownloadProgress`, `ScreenOption`. |
| `search` | `SearchService` (paginação: junta páginas, mede tempo, guarda o estado da consulta), `SearchProvider` (porta com `search(query, start, limit)` e `searchPage`), `SearchPage` (vídeos + `hasMore`), `InnerTubeSearchProvider` (API interna do YouTube: busca e continuação por HTTP), `YtDlpSearchProvider` (reserva), `SearchException`. |
| `media` | `PlaybackService` (estado e comandos de reprodução), `PlayerSession` (um player VLC; `readBytes()` via JNA), `VlcEngine` (localiza VLC do sistema/portátil), `StreamResolver`/`YtDlpStreamResolver` (URLs de vídeo/áudio + `totalBytes`), `ResolvedStream`, `ShowWindow`. |
| `download` | `DownloadService` (tarefas yt-dlp com progresso e cancelamento, gravando na pasta do dia), `DownloadStore` (índice JSON), `DownloadHandle`. |
| `playlist` | `PlaylistService`: fila observável (`ObservableList`), índice atual, operações de adicionar/mover/remover/limpar, `setLabel`, `removeById`, `restore`. `QueueStore`: persistência da fila em `queue.json` (lê/valida, `restore`, `attach` com debounce de 250 ms e escrita atômica, `flush`, `close`). |
| `api` | `LocalApiServer`: servidor HTTP local do plugin (`127.0.0.1`, portas 47810–47819) — `ping`, listar/adicionar/remover itens do YouTube na fila; CORS restrito; operações na thread FX. |
| `thumbnail` | `ThumbnailService`: cache de miniaturas em disco com download assíncrono (ignora arquivos locais). |
| `ytdlp` | `YtDlp`: descoberta do binário (setting → `PALCO_YTDLP` → `bin/` → `tools/` → PATH → `python -m yt_dlp`), cookies (manuais ou `autoCookieOptions()` do navegador padrão), `isBotCheck`, execução e `friendlyError`. `DefaultBrowser`: descobre o navegador padrão do sistema (Windows `reg query` do ProgId, Linux `xdg-settings`, macOS `defaults`, ou `PALCO_DEFAULT_BROWSER`). `YtDlpUpdater`: consulta a última release no GitHub, compara versões (`isNewer`, nunca rebaixa) e baixa/valida/instala o binário (`bin/yt-dlp(.exe)` ou caminho configurado). `YouTubeLinks`: extrai id de links colados (watch, youtu.be, shorts, live, embed). `YouTubeMetadata`: busca título/canal/duração de um link para a miniatura do cartão; `quickFetch`/`quickFetchOrFallback` (oEmbed, ~80 ms) para o plugin. |
| `ui` | Views, componentes reutilizáveis (`PreviewModal`, `SeekBar`, `VideoCard`, `ToggleSwitch`, `Icons`, `Ui`, `ToastType`) e `app.css`. |
| `util` | `Formatters` (tempo, visualizações, tamanho). |

Não há `embedding` nem cache de buscas: o modelo ONNX, o `SearchCacheService` e o `search-cache.json` foram removidos do projeto (ver `docs/BENCHMARK_BUSCA.md`).

## 2. SOLID aplicado

- **Responsabilidade única**: cada serviço tem um motivo de mudança. `SearchService` só pagina e orquestra a consulta; `InnerTubeSearchProvider`/`YtDlpSearchProvider` só executam a busca e filtram o que não é vídeo; `BufferTracker` só converte bytes lidos em tempo carregado; `PlaybackService` só mantém o estado da reprodução; `PlayerSession` só fala com o VLC; `ShowWindow` só apresenta a janela fullscreen; `SeekBar` só desenha e interpreta a barra (track, trecho carregado, preenchido e arrasto); `AppPaths` só resolve caminhos.
- **Aberto/fechado**: novos provedores de busca ou resolvedores entram implementando as portas existentes, sem alterar `SearchService`/`PlaybackService`. Novos componentes visuais estendem `SeekBar`/`Ui`/`VideoCard` sem tocar nos serviços.
- **Substituição de Liskov**: `YtDlpSearchProvider` e qualquer provedor de teste cumprem `SearchProvider`; `YtDlpStreamResolver` e dublês cumprem `StreamResolver`. Os testes usam exatamente essas substituições.
- **Segregação de interfaces**: portas pequenas e focadas (`SearchProvider`, `StreamResolver`). A UI não conhece `ProcessBuilder` nem detalhes do yt-dlp; o modal de prévia não conhece o VLC, só as propriedades de `PlaybackService`.
- **Inversão de dependência**: serviços recebem portas e `Supplier<AppSettings>` pelo construtor; `AppContext` é o único lugar que conhece implementações concretas. A UI recebe `AppContext` e `MainWindow` (navegação/modais), nunca cria serviços.

## 3. Padrões de projeto

| Padrão | Onde |
|---|---|
| **Facade** | `AppContext` (fachada de serviços) e `MainWindow` (fachada de navegação, modais e toasts para as views). |
| **Repository** | `DownloadStore` (índice de downloads em JSON). |
| **Strategy / Adapter** | `SearchProvider` é cumprida por `InnerTubeSearchProvider` (API do YouTube, padrão) e `YtDlpSearchProvider` (reserva automática); `StreamResolver`/`YtDlpStreamResolver` adapta a resolução de formatos (online, baixado ou arquivo local). |
| **Observer** | JavaFX Properties/Observables: `PlaybackService` expõe `previewVideo`, `previewPlaying`, `previewTime`, `previewLength`, `previewBuffered`, `showVideo`, `showActive`, `showPlaying`, `showTime`, `showLength`, `showBuffered`, `showVolume`, `showStatus`, etc.; `PlaylistService` expõe `items()` e `currentIndexProperty()`; `SeekBar` expõe `length`, `time`, `buffered` e `displayedTime`; as views se inscrevem e se atualizam. |
| **State** | `PlaybackService` concentra o estado (prévia parada/tocando, show fechado/ativo/pausado, fila, volume, mudo) e valida transições (ex.: só libera a barra até o trecho carregado). |
| **Command** | Métodos públicos de `PlaybackService` (`playPreview`, `togglePreview`, `seekPreview`, `stopPreview`, `playOnShow`, `playQueue`, `startShowAt`, `showTogglePlay`, `showSeek`, `showStop`, `showPrevious`, `showNext`, `showSetVolume`, `showToggleMute`, ...) chamados pela UI. |
| **Template Method / ciclo de vida** | `PlayerSession` encapsula criação, play, pause, stop, seek, volume, buffer e liberação do `MediaPlayer` vlcj; `DownloadService.DownloadTask` encapsula o ciclo de uma tarefa com progresso e cancelamento. |
| **Composite de UI** | `MainWindow.showModal(node)` empilha um backdrop + cartão sobre o conteúdo (usado por `PreviewModal` e pelos diálogos de "Adicionar vídeo" e de título personalizado); `hideModal()` desmonta e chama `previewModal.onClosed()`. |
| **Dependency Injection (manual)** | Construtores de serviços e views; `AppContext` como composition root. |
| **DTO** | `DownloadRecord`, `AppSettings`, `ResolvedStream` (serialização JSON via Jackson). |

## 4. Fluxos principais

### 4.1 Busca paginada (`SearchService.search(query, page)`)

1. A primeira página (`page = 1`) chama `provider.searchPage(query, 1, searchLimit)`. O `InnerTubeSearchProvider` faz `POST https://www.youtube.com/youtubei/v1/search` (cliente WEB, `hl=pt`, `gl=BR`, timeout 8 s) e lê `contents.twoColumnSearchResultsRenderer.primaryContents.sectionListRenderer.contents[].itemSectionRenderer.contents[].videoRenderer` (título, canal, duração, visualizações, AO VIVO); o token de `continuationItemRenderer` é guardado numa `Chain` por consulta. Se a API falhar (HTTP ≠ 200, timeout, formato inesperado), o `YtDlpSearchProvider` assume: `yt-dlp --flat-playlist --dump-single-json --skip-download --playlist-start 1 --playlist-end 20 "ytsearch20:<termo>"`.
2. São descartados canais, playlists, Shorts e transmissões futuras/estreias (id fora de 11 caracteres, `UPCOMING`, `ie_key` ≠ Youtube). `Video` sai com miniatura `i.ytimg.com/vi/<id>/mqdefault.jpg` e URL de watch; `SearchPage(videos, hasMore)` — `hasMore` é verdadeiro quando há token de continuação (ou, no yt-dlp, quando veio a quantidade pedida de entradas).
3. `SearchService` guarda a consulta atual e o próximo índice; as páginas seguintes usam o próximo token da `Chain` (no yt-dlp, `--playlist-start 21 --playlist-end 40` etc.; se o token não existir, cai para o yt-dlp). `SearchOutcome` carrega consulta, resultados, página, tamanho, `hasMore`, tempo e provedor.
4. `SearchView` dispara a primeira página ao pesquisar; **assim que a página aparece, `prefetchNext()` já busca a seguinte em segundo plano**. Ao rolar, `vvalue >= 0,55` (`NEAR_END`) anexa a página pronta sem espera (`appendIfReady`); `vvalue >= 0,90` (`BOTTOM`) mostra o rodapé "Carregando mais vídeos..." (`ensureNext`) se ela ainda não chegou, com nova tentativa após 4 s em caso de erro. A faixa de status mostra "Resultados do YouTube · N vídeos carregados · primeira página em X s · role para carregar mais". Log opcional: `-Dpalco.search.debug=true`.
5. Os três primeiros resultados já saem com pré-resolução de stream em segundo plano; passar o mouse num cartão agenda a pré-resolução (120 ms).

### 4.2 Reprodução (`PlaybackService`)

- **Três `PlayerSession` (VLC)**: **prévia** (operador, dentro do modal), **show** (janela fullscreen) e **espelho** (mostra o mesmo vídeo do show na tela "Ao vivo", criado com `silent=true` → opção `:no-audio`, portanto não gera um segundo som). `PlaybackService.attach(previewImageView, showMirrorImageView, showWindow)` guarda as `ImageView` e cria as sessões pelas fábricas `newPreviewSession()`, `newShowSession()` e `newMirrorSession()`.
- **Player novo a cada reprodução**: os players não são reaproveitados entre vídeos. `playPreview` → `resetPreviewSession()` (para/libera o player anterior e cria outro); `startShowAt` → `resetShowSessions()` (libera show e espelho e cria os dois novos); `showStop`/`failShow` → `releaseShowSessions()` antes de `showWindow.hide()`; `handlePreviewError` e o retry de `resolveAndPlayPreview` recriam o player da prévia; `handleShowFinished` com a tela aberta recria só o espelho. Motivo: no Windows o VLC pode ficar num estado em que não reanexa a superfície de vídeo (Direct3D) depois do fim de uma sequência, e como os players eram únicos para a sessão inteira nenhum vídeo seguinte tocava (nem prévia, nem show). Os listeners passam por `guarded(predicado, listener)`: eventos de um player já substituído (ex.: um `finished` atrasado do player antigo) são ignorados.
- **Áudio**: o YouTube só entrega vídeos como DASH (vídeo e áudio separados), então `PlayerSession` usa `player.media().prepare(videoUrl, opts)` + `player.media().addSlave(MediaSlaveType.AUDIO, audioUrl, true)` + `player.controls().play()` (o antigo `:input-slave` não era aplicado por esse caminho). O VLC só aceita volume/mudo depois de criar a saída de áudio, então `syncAudio()` reaplica o volume e o mudo desejados a cada `timeChanged`/`buffering` até `audio().volume() == alvo` e `audio().isMute() == alvo`. Validado com PulseAudio virtual: um único stream (show) a 80%, sem mudo.
- **Escada de reprodução**: quando o VLC não toca o stream (play() recusa ou chega evento de erro), `PlaybackService` tenta de novo na ordem `MAX_ONLINE_ATTEMPTS = 3`: (0) perfil padrão; (1) URLs novas com `PlayerSession.play(stream, volume, browserUserAgent=true)` → opções `:http-user-agent=<BROWSER_USER_AGENT>` (Chrome 131) e `:http-referrer=https://www.youtube.com/` (o YouTube responde 403 ao User-Agent `VLC/3.0.21` em muitas URLs); (2) `StreamResolver.resolveCompatible(video)` → `YtDlpStreamResolver` com o seletor `b[ext=mp4][vcodec^=avc1][height<=H]/b[ext=mp4][height<=H]/b[height<=H]/b` (arquivo único MP4 H.264+AAC, cache `id@H@compat`) e o mesmo User-Agent de navegador. Cada tentativa descarta o player (`resetPreviewSession`/`resetShowSessions`) e invalida o cache (`resolver.invalidate`). `previewFailureAttempt`/`showFailureAttempt` garantem que um erro repetido do VLC consuma uma única tentativa; `isFormatError` pula da tentativa 0 direto para a compatível quando o yt-dlp não acha formato. Esgotadas as tentativas online, `fallbackPreviewDownload`/`fallbackShowDownload` chamam `downloadService.download(video, ...)`: a prévia mostra "Baixando para tocar do arquivo... N%" (`previewStatus`, overlay do modal) e toca do arquivo local ao concluir (`playPreview`); o show fica aberto com `showStatus` "Baixando para tocar do arquivo... N%" e ao concluir chama `startShowAt(indexOf(video.id))`. Erro/cancelamento do download → `handlePreviewError`/`failShow`. `canRetryOnline(video)` (não local e não baixado) decide se a escada/fallback se aplica.
- **Escada de reprodução**: `MAX_ONLINE_ATTEMPTS = 2` — tentativa 0 = perfil padrão com User-Agent/Referer de navegador; tentativa 1 = formato compatível MP4 H.264 + UA de navegador; esgotadas, baixa e toca do arquivo local. O vigia de início virou `Timeline` JavaFX (`previewWatch`/`showWatch`, `WATCH_POLL_MS = 400`): sucesso quando o tempo passa de `STARTED_MS = 500` ms ou `isPlaying()`; falha quando `readBytes()` fica `STALL_TIMEOUT_MS = 6 s` sem avançar (stream lento que lê não é interrompido) ou `START_HARD_LIMIT_MS = 30 s`. Pré-resolução: `QueueView` resolve a linha ao passar o mouse (150 ms) e `AppContext.startBackgroundWork` pré-resolve o primeiro item da fila (`palco-prefetch-fila`).
- **Vigia de início (`START_TIMEOUT_MS = 25 s`)**: `armPreviewWatchdog(gen, attempt)`/`armShowWatchdog(gen, attempt)` — se em 25 s o tempo do vídeo não passou de 0,5 s (o VLC aceitou o stream mas ficou carregando para sempre), conta como falha daquela tentativa e a escada continua.
- **Log**: `core/Diag` grava em `logs/palco.log` cada início de prévia/show, tentativa (perfil/URL sem query), aceite/recusa do VLC, falha, download de reserva e encerramento com erro.
- **Espelho só na tela "Ao vivo"**: `setMirrorVisible(boolean)` (chamado em `MainWindow.navigate`) — fora dessa tela o `mirrorSession` fica parado (sem decodificar nem baixar o stream de novo); ao abrir, `startMirror(showStream, showBrowserUa)`.
- `playPreview(video)`: para a prévia anterior, resolve a origem e toca no `ImageView` do modal. `togglePreview`, `seekPreview(ms)`, `stopPreview`, `setPreviewVolume`.
- `playOnShow(video, queueIndex)` / `playQueue()` / `startShowAt(index)`: resolve a origem — **arquivo local** (`Video.localPath`), depois **arquivo baixado** (`DownloadStore.find(videoId)`) e, por último, `YtDlpStreamResolver` (URLs de vídeo/áudio, cache em memória de 8 min, chamadas simultâneas compartilhadas). A janela do show abre **imediatamente** no clique (na tela escolhida) e o vídeo entra assim que o link fica pronto; o espelho da tela "Ao vivo" recebe o mesmo stream.
- **Status do show** (`showStatus`): "Reproduzindo online" / "Reproduzindo do arquivo baixado" / "Reproduzindo do arquivo do computador".
- **Trecho carregado**: `PlayerSession.readBytes()` lê `libvlc_media_get_stats` (JNA) → `i_read_bytes`; `ResolvedStream.totalBytes` vem do `clen=` da URL do googlevideo. Como `i_read_bytes` é acumulado desde o início e **não zera** ao avançar/voltar, o cálculo fica no `BufferTracker`: `start(totalBytes)` num vídeo novo, `onSeek(targetMs, readBytesAtual)` guarda o novo ponto de partida (`sessionStartMs`) e a base de bytes (`baseBytes`), `update(timeMs, lengthMs, readBytes)` devolve `sessionStartMs + fração lida × duração` (monotônico, nunca atrás do ponteiro) e `reset()` quando para. `PlaybackService` mantém um tracker para a prévia e outro para o show (`previewBuffer`/`showBuffer`) e chama `onSeek` em `seekPreview`/`showSeek` com `readBytes()` lido antes do seek. Assim, depois de avançar, o trecho carregado continua à frente do ponteiro e a barra permite novos avanços; voltar preserva o trecho já carregado. Sem total conhecido (arquivo local) a barra inteira fica liberada.
- **Autoavanço**: ao terminar o vídeo do show, toca o próximo da fila (pré-resolvido enquanto o atual toca); ao terminar a fila, fecha o show (configurável). `showStop` para o player e encerra o show; `showTogglePlay`, `showSeek`, `showPrevious`, `showNext`, `showSetVolume`, `showToggleMute` operam o show e o espelho.
- `ShowWindow` é um `Stage` sem decoração, fullscreen no monitor escolhido (`Screen.getScreens()`, índice com `Math.floorMod`), `alwaysOnTop` somente quando há mais de um monitor, cursor oculto; contém apenas um `StackPane` preto com a `ImageView`.
- Volume do show e da prévia são propriedades observáveis persistidas em `AppSettings`.

### 4.3 Download (`DownloadService`)

- `download(video, listener)` cria um `DownloadTask` em thread virtual/daemon que executa `yt-dlp -f "bv*[height<=H]+ba/b[height<=H]/b" --merge-output-format mp4` para a **pasta do dia** (`AppPaths.dailyDownloadDir(downloadDir, LocalDate.now())` → `<pasta de downloads>/AAAA-MM-DD/`), com nome `<título> [<id>].mp4`. Vídeos baixados no mesmo dia ficam juntos.
- O progresso é lido das linhas do yt-dlp (`--newline --progress-template "download:%(progress._percent_str)s|%(progress._speed_str)s|%(progress._eta_str)s"`) e publicado como `DownloadProgress` (estágio PREPARING/DOWNLOADING/MERGING/DONE/ERROR/CANCELLED, porcentagem, velocidade, ETA). Ao concluir, `DownloadStore.put` grava o `DownloadRecord` e a UI atualiza o cartão (etiqueta BAIXADO).
- `download(video, listener)` é idempotente por vídeo (uma tarefa por id, vários ouvintes). Além dos ouvintes da tarefa, `DownloadService` tem `stateListeners` (`Consumer<DownloadProgress>`) avisados a cada emissão (inclusive DONE/ERROR/CANCELLED) e com `null` no encerramento — é assim que a tela Fila mostra barra + porcentagem em tempo real, centraliza os avisos de conclusão/erro/cancelamento e atualiza as linhas sem reconstruí-las. `progressOf(id)` devolve o último progresso de um download ativo e `cancel(id)` cancela.
- **Baixar entra na fila**: `VideoCard.toggleDownload` chama `playlist.add(video)` ao iniciar; na Fila, cada linha tem botão de baixar/cancelar (`QueueView.toggleDownload`) e barra + porcentagem (`refreshDownload`). Remover um item (`removeFromQueue`) ou "Limpar" cancela o download em andamento, chama `DownloadStore.remove(id, true)` (apaga o arquivo do disco), invalida o stream em cache e avisa o operador.
- `DownloadHandle` permite cancelar (destroy do processo) e acompanhar (`isDone`).

### 4.4 Adicionar à fila por link ou arquivo do computador

- O botão **"Adicionar vídeo"** (fila) abre um modal com: campo de link do YouTube, campo de título personalizado (opcional, ex.: "Louvor especial: Adriana, Provia e Verde") e a seção "OU ESCOLHA UM ARQUIVO DO COMPUTADOR" com `FileChooser` (mp4/m4v/mkv/mov/webm/avi/wmv/flv/mpg/mpeg/ts/3gp, diretório inicial = pasta de downloads).
- **Link**: `YouTubeLinks.idFrom(url)` valida o id; `YouTubeMetadata` busca título/canal/duração em segundo plano para o cartão já sair com miniatura e nome reais; o título personalizado vira `Video.label` (`displayTitle()`). A miniatura vem de `i.ytimg.com/vi/<id>/mqdefault.jpg`.
- **Arquivo do computador**: `addLocalFile` cria `Video` com `id="local:<caminho minúsculo>"`, `title` = nome sem extensão, `channel="Arquivo do computador"`, `localPath` = caminho, `durationSeconds=-1`; a linha na fila mostra ícone de pasta e a etiqueta "ARQUIVO DO COMPUTADOR"; o lápis permite definir o título personalizado. `YtDlpStreamResolver.resolve` devolve `ResolvedStream.localFile` (verifica `Files.isReadable`), `prefetch` ignora locais e `ThumbnailService.load` retorna cedo.

### 4.5 Configurações (`SettingsStore` + `AppSettings`)

- `settings.json` é lido na inicialização; valores fora de faixa são corrigidos por `validate()` (telas ≥ 0, volumes 0–100, `searchLimit` 4–50, altura 720/1080/1440/2160).
- `settingsRevision` (atual 2): arquivos de preferências antigos não têm o campo (revisão 0) e são migrados uma única vez — `autoAdvance` passa a `false` (padrão novo) e a revisão vira 2; a partir daí a escolha do operador é preservada.
- `AdminView` edita uma cópia e só aplica ao salvar (`AppContext.saveSettings`), que grava de forma atômica (`.tmp` + move) e notifica os serviços (`PlaybackService.applySettings` ajusta volume/topo; `MainWindow` reposiciona a janela do operador se o monitor mudar).
- **Pasta de downloads**: campo de texto + "Escolher pasta" (`DirectoryChooser`) + "Abrir pasta" (`MainWindow.openPath`); vazio = pasta padrão (`<dataDir>/downloads`). Os downloads vão sempre para a subpasta do dia.

### 4.6 Fila persistente (`QueueStore`)

- `AppPaths.queueFile()` = `dataDir/queue.json`, formato `{"version":1,"items":[Video...]}` (os getters derivados de `Video` — `displayTitle`, `isLocalFile`, `hasCustomLabel`, `watchUrl`, `durationLabel`, `viewsLabel` — têm `@JsonIgnore`, então o JSON guarda só os campos de dados).
- Na abertura, `AppContext` chama `queueStore.restore(playlist)` (valida ids: descarta vazios e duplicados; item `local:` cujo `localPath` não existe mais é descartado; o restante volta na ordem gravada, com `label`/título personalizado) e `queueStore.attach(playlist)` (registra `ListChangeListener`). Log `[Palco] Fila restaurada com N vídeos.`.
- Cada mudança na `ObservableList` (inclui `setLabel`, `removeById`, reordenação e as mudanças feitas pela API do plugin) tira um instantâneo imutável na thread FX e agenda a gravação; a thread daemon `palco-queue-save` grava depois de 250 ms de silêncio, em arquivo temporário + `Files.move(ATOMIC_MOVE, REPLACE_EXISTING)`. `flush()`/`close()` gravam imediatamente o que estiver pendente (chamados no `AppContext.close()`). O selo BAIXADO não vai no `queue.json`: continua vindo de `downloads.json`. A seleção do show (item atual) não é restaurada.

### 4.7 Plugin do navegador e API local (`LocalApiServer` + `plugin/`)

- O plugin (`plugin/`, Manifest V3, sem dependências) roda no Chrome/Edge: `content.js` injeta o botão "Adicionar à fila" na página de um vídeo do YouTube (`ytd-watch-metadata #actions #top-level-buttons-computed`; flutuante em Shorts/fallback), reage a `yt-navigate-finish` e mudanças do DOM; `background.js` (service worker) descobre a porta do app com `GET /api/v1/ping` de 47810 a 47819 (guarda em `chrome.storage.local`), expõe as mensagens `palco:ping/queue/add/remove`, atualiza o badge com a contagem de vídeos do YouTube na fila e trata o comando `Alt+Shift+P`; `popup.html/js` mostra o status, o vídeo da aba atual (via `chrome.tabs.query` + `palco:video-info`) e a lista da fila, com remover por item, atualizando a cada 2,5 s.
- `LocalApiServer` (`com.sun.net.httpserver.HttpServer`, executor de threads virtuais, bind só em `127.0.0.1`): `GET /api/v1/ping` → `{app, version, port}`; `GET /api/v1/queue` → `{ok, app, version, items:[...]}` só com itens do YouTube (`id`, `title`, `label`, `displayTitle`, `channel`, `durationSeconds`, `url`, `thumbnailUrl`, `live`, `local`, `downloaded`) — itens `local:` nunca saem; `POST /api/v1/queue` (`{"url"}`/`{"videoId"}`, opcional `"title"`; exige `Content-Type: application/json` → 415; link inválido → 400; já na fila → 200 `already:true`; título/canal por `YouTubeMetadata.quickFetchOrFallback`) → 201; `DELETE /api/v1/queue/{videoId}` (ou `?id=`) → 200 ou 404. `Origin` aceito: `chrome-extension://`, `moz-extension://`, `safari-web-extension://`, `http://127.0.0.1[:porta]`, `http://localhost[:porta]` ou ausente; qualquer outro → 403. Respostas com CORS + `Access-Control-Allow-Private-Network: true`.
- Toda operação toca a fila na thread JavaFX (`onFx(Callable)`, timeout 15 s). Adicionar usa `playlist.add(video)` (o `QueueStore` grava); remover usa o mesmo caminho da Fila: se o item removido é o atual e o show está ativo, `playback.showStop()`; se estava baixando, `downloadService.cancel(id)`; `playlist.remove(index)`; se estava baixado, `downloads.remove(id, true)` (apaga o arquivo baixado) e `streamResolver.invalidate(id)`. O `notifier` do servidor mostra um toast no `MainWindow` ("Adicionado pelo plugin: ...").
- `AppContext.applyPluginSettings(settings)` inicia (thread `palco-plugin-api`) ou para o servidor conforme `pluginEnabled`/`pluginPort`; é chamado em `startBackgroundWork()` e em `saveSettings()`. Porta ocupada → tenta as 9 seguintes; o log informa a porta real (`API do plugin em http://127.0.0.1:<porta>`).

## 5. Interface

- **Shell**: `MainWindow` usa `BorderPane` com sidebar (marca, navegação **Buscar / Fila / Ao vivo / Administração**, link **Créditos** e versão `AppInfo.VERSION`), header (título/subtítulo, pill "Show ao vivo/fechado"), faixa de avisos e `contentHost` (`StackPane`) que troca as views (apenas uma visível/gerenciada por vez).
- **Créditos (`MainWindow.showCreditsModal`)**: aberto pelo `Hyperlink` "Créditos" no rodapé da sidebar; cartão com logo, nome, tagline, grupo "IGREJA" (IASD - Igreja Adventista do Sétimo Dia), grade Autor / E-mail / Versão e botão Fechar. O e-mail é um `Hyperlink` que copia o endereço (toast) e abre o cliente de e-mail (`Desktop.mail(mailto:)`). Estilos `credits-*`/`sidebar-credits-link` no `app.css`.
- **Tema**: `app.css` escuro com gradiente de marca (`#FF3B5C → #FF5A45 → #FF9A3D`), cartões arredondados, sombras suaves, tipografia Inter (embutida ou fallback do sistema), classes utilitárias (`.panel`, `.badge`, `.btn-primary`, `.chip`, `.toast`, `.skeleton`, `.modal-backdrop`, `.dialog-card`, ...).
- **Buscar (`SearchView`)**: campo de pesquisa, resultados em `VideoCard` (miniatura, duração, título, canal, visualizações, ações: **Prévia**, **Tocar no show**, **Fila** e **copiar link** (🔗); selo **BAIXADO** quando o vídeo já está no disco) com scroll infinito e próxima página pré-carregada. **Não há download na busca**: o download fica somente na tela Fila.
- **Splash screen (`PalcoApp`)**: `Stage` UNDECORATED 480×340 no tema escuro (ícone 108 px, "Palco Studio", subtítulo, barra indeterminada própria com `TranslateTransition` e o rótulo da etapa). `PalcoApp.start` mostra o splash, cria o `AppContext` numa thread virtual (`palco-boot`) e, com `Platform.runLater`, monta o `MainWindow`, mostra a janela do operador e fecha o splash; erro no boot fecha o splash e abre um `Alert`. Log `[Palco] Pronto em N ms`.
- **Fila (`QueueView`)**: "Adicionar vídeo", "Limpar", "Tocar sequência"; linhas com posição, miniatura, título (personalizado em destaque, original abaixo), canal, etiquetas BAIXADO / ARQUIVO DO COMPUTADOR, botões subir/descer, lápis (título), prévia (modal, um clique), tocar no show, copiar link, baixar/cancelar com barra + porcentagem e remover (apaga o arquivo baixado).
- **Foco**: `MainWindow.refocusOperator()` traz a janela do operador para frente/foco 120/500/1300 ms após o show abrir — sem isso, no Windows o primeiro clique na janela do operador só servia para ativá-la (a prévia da fila parecia exigir dois cliques).
- **Ao vivo (`PlayerView`)**: espelho do show em 16:9 (mesmo vídeo, mesmo tempo), título e "Vídeo N de M na fila", status, `SeekBar` com trecho carregado (mesmo `BufferTracker` da prévia), anterior / play-pause / próximo, volume, "Encerrar show" (botão com ícone de X) e "A seguir na fila". Sem nada no show, mostra apenas "Nada sendo reproduzido na tela do show" com atalhos "Ir para a busca" e "Abrir a fila".
- **Prévia (`PreviewModal`)**: modal flutuante sobre a janela do operador (aberto pela busca ou pela fila), com a imagem do vídeo, `SeekBar` arrastável (mostra o trecho carregado e limita o arrasto), tempos atual/total, play/pause, parar, volume e "Tocar no Show" (fecha o modal e abre o show). X, ESC ou clique no fundo fecham e param a prévia.
- **`SeekBar`** (novo componente): `lengthProperty()`, `timeProperty()`, `bufferedProperty()`, `displayedTimeProperty()`, `setOnSeek(Consumer<Long>)`; desenha track, trecho carregado (`.seek-bar-buffer`), preenchido (`.seek-bar-fill`) e thumb (`.seek-bar-thumb`); `maxSeekMillis()` = mínimo entre duração e trecho carregado. Substituiu o `Slider` do JavaFX (cuja skin não permitia pintar o buffer nem limitar o arrasto de forma confiável).
- **Administração (`AdminView`)** (criada só na primeira abertura, junto com a `QueueView` — views preguiçosas no `MainWindow.navigate`): monitores do operador e do show, comportamento do show (sempre no topo, fechar ao fim da fila, ocultar cursor, autoavanço — desligado por padrão), volume, altura máxima, quantidade de resultados por página, **Plugin do navegador** (liga/desliga, porta, status "Ativo em http://127.0.0.1:…", passos de instalação e "Abrir pasta do plugin"), yt-dlp/cookies, pasta de downloads, pasta de dados, licenças.
- **ShowWindow**: `StageStyle.UNDECORATED`, fullscreen, sem cursor, sem filhos além da imagem; `Esc`/cliques não fazem nada — todo controle vem do operador.

## 6. Dados persistidos

`AppPaths` (padrão `~/.palco-studio`, ou `-Dpalco.dataDir` / `PALCO_DATA_DIR`):

| Arquivo | Conteúdo |
|---|---|
| `settings.json` | `AppSettings` (telas, show, qualidade, yt-dlp/cookies, pasta de downloads, `pluginEnabled`, `pluginPort`). |
| `queue.json` | Fila salva: `{"version":1,"items":[Video...]}` — ordem, títulos personalizados e dados do vídeo; gravada com debounce de 250 ms e restaurada na abertura. |
| `downloads.json` | `{"records":[{videoId, title, channel, path, sizeBytes, downloadedAt}]}`. |
| `downloads/AAAA-MM-DD/` | arquivos MP4 baixados, agrupados pela data do download. |
| `thumbnails/` | miniaturas `https://i.ytimg.com/vi/<id>/...` em cache; `ThumbnailService.cleanupCache()` apaga as com mais de 14 dias sem uso e limita o total a 800 arquivos / 60 MB (ao iniciar e a cada 6 h); a data é renovada quando a miniatura é usada. |
| `tmp/`, `logs/` | arquivos temporários e logs. |

A busca fica em memória (não é persistida). A fila é persistida em `queue.json` (seção 4.6); a seleção do show e o que estava tocando não são.

## 7. Concorrência e ciclo de vida

- JavaFX roda na thread de aplicação; operações lentas (busca yt-dlp, resolução de stream, download, miniaturas) rodam em threads dedicadas e publicam resultados com `Platform.runLater` ou propriedades observáveis.
- **Comandos de controle do VLC fora da thread JavaFX**: `libvlc_media_player_set_pause` e `libvlc_media_player_set_time` respondem pela thread de entrada do VLC e ficam esperando enquanto ela está ocupada (conectando, enchendo o buffer, encerrando) — o vigia de interface pegou a thread JavaFX presa mais de 70 s em `set_pause` chamado por `PlaybackService.startShowAt` (`previewSession.pause()`). `PlayerSession` agora tem um executor virtual de thread única (`palco-vlc-ctl-<nome>`): `togglePause`, `pause`, `seek`, `setVolume`, `setMute` e `applyAudio` só enfileiram (`post(Runnable)`), em ordem; `release()`/`releaseAsync()` chamam `control.shutdownNow()` e fazem stop + release em thread virtual própria.
- **Player novo só depois de liberar o anterior**: `PlaybackService.pendingReleases` guarda as threads de `releaseAsync`; `awaitReleases()` (no executor, nunca na FX) faz join com teto `RELEASE_WAIT_MS = 1.500` antes de `Platform.runLater` criar o player em `resolveAndPlayPreview`, `resolveShow` e `setMirrorVisible(true)` — criar um player durante a liberação do anterior deixava o novo "tocando" em 0:00 (e mudo no Windows). Sessões são criadas sob demanda e zeradas para `null` ao liberar.
- **Vigia de interface**: `core/UiWatchdog` (thread daemon `palco-ui-watchdog`, iniciada em `PalcoApp.buildMain` após `closeSplash`) agenda `Platform.runLater` a cada 500 ms e mede o atraso; ≥1,5 s → `[ui] Interface demorou N ms para responder`; ≥3 s → `[ui] Interface travada há N ms` com as pilhas de `JavaFX Application Thread` e `QuantumRenderer` (repetido a cada 5 s); ao voltar → `[ui] Interface voltou a responder após N ms travada`.
- **VLC nunca para na thread JavaFX**: `libvlc_media_player_stop`/`release` esperam a thread de entrada encerrar e podem bloquear vários segundos em stream de rede. `PlayerSession.stopAsync()`/`releaseAsync()` fazem stop/release em thread virtual; `PlaybackService.dispose()` usa `releaseAsync()`; `stopPreview`/`stopMirror` usam `stopAsync()`; `shutdown()` libera os três players em paralelo e espera no máximo 3 s antes de `vlcEngine.close()`.
- `ProcessRunner` usa `ProcessBuilder`, lê stdout/stderr em threads leves, aplica timeout e devolve `ProcessResult` (código, saída, erro, duração) — base de `YtDlp`.
- `PalcoApp.stop()` chama `AppContext.close()` (grava a fila pendente com `queueStore.close()`, para o `LocalApiServer`, para players VLC e executor de downloads) e `Platform.exit()`.
- Threads de fundo: `palco-queue-save` (gravação da fila com debounce), `palco-plugin-api` (início do servidor local), executor de threads virtuais do `HttpServer` (requisições do plugin, que voltam para a thread FX via `Platform.runLater`/`FutureTask`).
- Boot: `PalcoApp.start` (thread JavaFX) mostra o splash e dispara `AppContext.create()` numa thread virtual; a construção do `MainWindow` (inclui `PlaybackService.attach`, que inicializa o VLC) roda na thread JavaFX com o splash na tela. `AppContext.startBackgroundWork()` é chamado 350 ms depois de a janela aparecer: aquecimento da busca (InnerTube), `ytDlp.probe()` e `downloadStore.cleanupLeftovers()` em threads virtuais — antes rodavam no construtor do contexto e disputavam CPU/rede com a abertura.
- `MainWindow` cria `SearchView`, `PreviewModal` e `PlayerView` (o espelho precisa da `ImageView` no `attach`) no início; `QueueView` e `AdminView` são criadas na primeira navegação e depois alternam visibilidade/gerenciamento, preservando estado (fila, busca, player) entre navegações.

## 8. Empacotamento

- **Windows**: `dist/PalcoStudio-Windows-x64/` com `Palco Studio.exe` (launcher nativo C compilado com mingw-w64, ícone e versão embutidos; fonte em `packaging/launcher/launcher.c`), `Iniciar Palco Studio.bat`, `app/` (jar 1.0.0 + 14 jars de runtime: JavaFX `win` 21.0.13, vlcj, JNA, Jackson, slf4j), `plugin/` (extensão do navegador, carregar sem compactação), `runtime/` (Temurin JRE 21 x64), `vlc/` (VLC 3.0.21 portátil), `bin/yt-dlp.exe`, `bin/ffmpeg.exe`, `licencas/`, `LEIA-ME-WINDOWS.txt`. Sem `models/`.
- **Linux**: `dist/PalcoStudio-Linux-x64/` com `iniciar-palco-studio.sh` (usa Java 21 e VLC do sistema), `app/` (jar 1.0.0 + 14 jars Linux), `plugin/`, `bin/yt-dlp`.
- **Plugin**: `plugin/build.sh` valida o manifest, roda `node --check` nos scripts, gera `dist/plugin/PalcoStudio-Plugin-1.0.0.zip` (sem `build.sh`/`package.json`/`README.md`) e copia a pasta para `dist/PalcoStudio-Windows-x64/plugin` e `dist/PalcoStudio-Linux-x64/plugin`. Zips da entrega (gerados pelo workflow `release.yml` ao publicar uma release): `PalcoStudio-Windows-x64.zip`, `PalcoStudio-Linux-x64.zip`, `PalcoStudio-<versão>-fontes.zip` (fontes + `plugin/`) e `PalcoStudio-Plugin-<versão>.zip`.
- O launcher passa `-Dpalco.home=<pasta do pacote>` para que `VlcEngine` encontre `vlc/libvlc.dll` e `vlc/plugins`, e `YtDlp` encontre `bin/yt-dlp.exe`.
- **JVM**: os três iniciadores (`launcher.c`/`Palco Studio.exe`, `Iniciar Palco Studio.bat`, `iniciar-palco-studio.sh`) usam `-Xms128m -Xmx768m -XX:+UseG1GC -XX:MaxGCPauseMillis=40 -XX:ReservedCodeCacheSize=128m` (em builds anteriores: `-Xmx512m -Xms64m -XX:+UseSerialGC -XX:MaxNewSize=64m -XX:ReservedCodeCacheSize=48m -XX:TieredStopAtLevel=1`; antes, `-Xmx1g`): heap menor, coletor sem threads de fundo, geração jovem limitada e só C1 (abertura mais rápida, menos memória). Miniaturas em memória: 480×270, no máximo 160 imagens (`ThumbnailService`).

## 9. Testes

`mvn test` executa 64 testes JUnit 5:

- `AppPathsTest` (3): diretórios via propriedades, pasta de downloads padrão/override e pasta do dia.
- `SettingsStoreTest` (6): padrões (avanço automático desligado), salvar/recarregar, `validate()`, arquivo corrompido, `replace`, migração de arquivo antigo (revisão).
- `BufferTrackerTest` (4): crescimento por bytes, buffer à frente após avançar, voltar preserva o trecho, tamanho desconhecido libera a barra.
- `InnerTubeSearchProviderTest` (2): leitura de duração e de visualizações (pt/en) do JSON do YouTube.
- `ThumbnailServiceTest` (3): apaga miniaturas antigas e mantém as recentes, apaga restos `.part-` antigos, limita a quantidade de arquivos.
- `DownloadServiceTest` (5): leitura da porcentagem e de valores "Unknown/NA" do progresso do yt-dlp, seletor de formato com e sem ffmpeg, descoberta do ffmpeg em `bin/`.
- `YtDlpStreamResolverTest` (6): extração de `clen`/`totalBytes`, URL progressiva, arquivo local, perfil compatível (MP4 H.264 único), perfil padrão inalterado, chave de cache própria do perfil compatível.
- `PlaylistServiceTest` (8): deduplicação, `playNow`, inserção após o atual, remoção, movimentação, limpeza, índice inválido, título personalizado.
- `SearchServiceTest` (3): primeira página com `hasMore`, segunda página com o índice seguinte, consulta vazia.
- `YouTubeLinksTest` (2): extração de id de links do YouTube e rejeição de links inválidos.
- `DownloadFilesTest` (3): reconhecimento de sobras (`.f140.m4a`, `.part`, `.ytdl`), limpeza do áudio/partes do mesmo vídeo preservando o arquivo final e arquivos de outros vídeos, e remoção do `.m4a` junto com o vídeo (via `DownloadStore`).
- `DefaultBrowserTest` (2): tradução do ProgId do Windows e do `.desktop` do Linux para o nome que o yt-dlp entende.
- `YtDlpUpdaterTest` (6): extração da tag do redirecionamento do GitHub, comparação numérica de versões, "nunca rebaixar", alvo do binário (padrão ou configurado), cookies automáticos só quando não há configuração manual, reconhecimento de mensagens anti-bot.
- `QueueStoreTest` (7): ida e volta (ordem e títulos personalizados), gravação automática após mudanças na fila (debounce), remoção e reordenação persistidas, descarte de arquivo local que não existe mais preservando os vídeos do YouTube, arquivo corrompido/ausente começa vazio, ids duplicados/em branco ignorados, JSON só com os campos necessários para restaurar.
- `LocalApiServerTest` (4): origem aceita para extensões de navegador e programas locais, origem de página comum rejeitada, padrões do plugin (ligado, porta 47810), porta limitada à faixa 1024–65535 e copiada. O fluxo HTTP completo (ping, listar, adicionar, duplicado, 400/403/404/415, remover) foi validado no app com o plugin real (ver `docs/ESTADO_PROJETO.md`).
