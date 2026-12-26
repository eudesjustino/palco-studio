# Benchmark da busca, da resolução e do carregamento (v1.2.0)

## Objetivo

Medir e comparar as escolhas da v1.1.0: busca paginada estilo YouTube (com scroll infinito), remoção do cache semântico, provedor de busca (yt-dlp x NewPipeExtractor) e as otimizações de abertura de vídeo.

## Ambiente das medições

- Sandbox Linux ARM64 (Ubuntu 24.04), 8 vCPU, acesso à internet; Java 21; yt-dlp 2026.12.12.
- Rede sem proxy; resultados de busca "flat" (sem abrir a página de cada vídeo).
- Script reproduzível: `PALCO_YTDLP=dist/PalcoStudio-Linux-x64/bin/yt-dlp scripts/benchmark_busca.sh 20 "louvor" "hino" ...` (usa `yt-dlp --flat-playlist --dump-single-json --skip-download "ytsearch20:<termo>"`).

## v1.1.1 — busca direta na API do YouTube (InnerTube) x yt-dlp

A partir da 1.1.1 a busca usa primeiro o endpoint interno do site do YouTube (`POST https://www.youtube.com/youtubei/v1/search`, cliente WEB, `hl=pt`, `gl=BR`), sem iniciar processo nenhum; o yt-dlp continua como reserva automática.

| Operação | yt-dlp (1.1.0) | InnerTube (1.1.1) |
|---|---|---|
| 1ª página (17–20 vídeos) | 1,31–1,55 s (processo Python + rede) | **0,58–0,70 s** na interface; 1,04 s na primeira chamada sem aquecimento (TLS) |
| Página seguinte | novo `ytsearch40` + `--playlist-start 21`: ~1,4 s | token de continuação (`continuationCommand.token`): **~0,67 s** |
| Página 3 (continuação) | ~1,4 s | ~0,67 s |
| Aquecimento | — | conexão aberta em segundo plano na inicialização (`warmUp`) |

Observações: a 1ª página do InnerTube trouxe 17 vídeos para "hino" (o site intercala estantes de Shorts/playlists, que são descartadas) e as seguintes 20 cada; o app não depende do número exato porque a página seguinte usa o token de continuação. As visualizações vêm formatadas ("9.716.848 visualizações", "83,9 mil visualizações") e são convertidas para número aproximado (`parseViews`). Se a API responder erro, timeout (8 s) ou formato inesperado, o `YtDlpSearchProvider` assume a mesma página sem o operador perceber.

Além da busca, a 1.1.1 pré-carrega a página seguinte assim que a atual aparece (`SearchView.prefetchNext`) e a anexa ao passar de 55% da rolagem — o operador não espera o carregamento ao chegar perto do fim.

## Busca no YouTube (yt-dlp) — uma página de 20 vídeos

| Termo | Vídeos na página | Tempo |
|---|---|---|
| louvor | 20 | 1.520 ms |
| hino | 20 | 1.543 ms |
| adoração | 20 | 1.535 ms |
| instrumental | 20 | 1.389 ms |
| playback | 20 | 1.548 ms |

Mediana ≈ **1,53 s** para 20 vídeos (antes, com 12 itens e cache semântico, ~1,46 s). Na interface a faixa de status mostra "Resultados do YouTube · 20 vídeos carregados · primeira página em 1,4 s · role para carregar mais". A página seguinte é pedida com `--playlist-start 21 --playlist-end 40` (e assim por diante) e só é buscada quando o operador rola a lista até perto do fim, sem botão.

### Por que o cache semântico foi removido

O cache vetorial (modelo MiniLM ONNX de 384 dimensões + tokenizer DJL) custava ~118 MB no pacote, 8 jars extras, 1–2 s de carregamento do modelo na inicialização e uma superfície de manutenção grande (limiar, afinidade, repositório JSON) para economizar ~1,5 s em buscas repetidas — que na operação real são raras (o operador busca termos diferentes a cada culto). A v1.1.0 removeu `br.com.palco.embedding.*`, `SearchCacheService`, o cache em `search-cache.json` e as dependências `onnxruntime`, `tokenizers` e transitivas: o pacote ficou ~130 MB menor e a busca vai direto ao YouTube, com o mesmo tempo de ~1,5 s.

## Resolução de stream e abertura do vídeo

| Operação | Antes (v1.0.0) | Agora (v1.1.0) |
|---|---|---|
| Resolver o stream com `yt-dlp -g` (URL pronta) | 1,7–2,5 s | **~1,7 s** (formato MP4 progressivo único; 3/3 medições em 1,7 s) |
| Mesmo vídeo resolvido de novo em < 8 min | nova chamada ao yt-dlp | cache em memória (8 min), instantâneo |
| Resoluções simultâneas do mesmo vídeo | duas chamadas | uma só (chamadas compartilhadas) |
| Passar o mouse sobre um resultado | nada | pré-resolução em segundo plano (120 ms) |
| Três primeiros resultados da busca | nada | já saem resolvendo |
| Clique em "Tocar no show" | tela do show abria depois de resolver | tela do show abre no clique; o vídeo entra assim que o link fica pronto |
| Próximo item da fila | resolvido só ao terminar o atual | pré-resolvido enquanto o atual toca |
| Buffer inicial do VLC (online) | 800 ms (ou 500 ms) | 500 ms (`:network-caching=500`, `:http-reconnect`) |
| Aceleração de vídeo | padrão | `--avcodec-hw=any` (usa aceleração de hardware quando existe) |

O prefetch não altera o resultado: se o vídeo pré-resolvido for tocado, a URL já está pronta; se o prefetch falhar, o erro só aparece quando o operador manda tocar (e o clique tenta resolver de novo).

### Trecho carregado na barra de progresso

O tamanho do arquivo vem da própria URL do YouTube (`clen=...`), sem nenhuma requisição extra. Na 1.1.1 o cálculo passou a ser feito pelo `BufferTracker`: o contador `i_read_bytes` do VLC é cumulativo e não zera ao avançar/voltar, então o trecho carregado passa a ser medido a partir do ponto do último seek (`sessionStartMs` + bytes lidos desde `baseBytes`). Sem isso, depois de um avanço o trecho claro ficava atrás do ponteiro e a barra não deixava avançar de novo; com o tracker, o buffer continua à frente após o salto e voltar preserva o trecho já carregado (mesma lógica na prévia e no Ao vivo). O VLC informa quantos bytes já leu (`libvlc_media_get_stats` → `i_read_bytes`), e o `SeekBar` converte isso em tempo para pintar o trecho claro (carregado) e limitar o arrasto. Quando o tamanho é desconhecido (arquivo local, link sem `clen`) a barra inteira fica liberada.

## Comparação qualitativa: yt-dlp x NewPipeExtractor

| Critério | yt-dlp (escolhido) | NewPipeExtractor |
|---|---|---|
| Forma de uso | Executável único (Python empacotado); chamado por processo | Biblioteca Java; exige código de integração, cliente HTTP e tratamento de exceções próprias |
| Busca paginada | `ytsearch{end}:` com `--playlist-start`: uma chamada por página, ~1,5 s para 20 itens | Extrai da página de resultados do YouTube; sensível a mudanças de layout e a testes anti-bot |
| Filtragem | O provedor descarta canais, playlists e transmissões futuras (`ie_key`, id de 11 caracteres, URLs `/channel/`, `/playlist`) | Exigiria o mesmo filtro manual |
| Resolução de stream | Mesmo binário, `-f` + `-g`, com suporte a DASH/HLS e mesclagem | Necessária biblioteca adicional e atualizações frequentes |
| Download | Nativo, com progresso, retomada e mesclagem | Fora do escopo do extrator |
| Manutenção | Projeto muito ativo; basta substituir `bin/yt-dlp.exe` | Atualizações dependem da biblioteca e de integração própria |
| Empacotamento | `bin/yt-dlp.exe` (Windows) ou `bin/yt-dlp` (Linux); sem dependências no classpath | Jar + dependências + código de cola |
| Cookies/anti-bot | `--cookies` e `--cookies-from-browser` prontos (expostos na Administração) | Exigiria implementação própria de sessão |

## Decisão

Manter **yt-dlp** como provedor único de busca, resolução de stream e download, atrás das portas `SearchProvider`/`StreamResolver`, agora com busca paginada (`SearchPage`/`searchPage(query, start, limit)`) e filtro de canais/playlists. O NewPipeExtractor permanece como alternativa viável para uma futura implementação de `SearchProvider`, sem impacto no restante da arquitetura.

## Observações

- A busca online depende do YouTube: em IPs de datacenter/VPN é comum a verificação "confirme que você não é um robô" em alguns vídeos específicos; nesse cenário use cookies (Administração), baixe o vídeo ou use um arquivo do computador. A busca "flat" funcionou no sandbox em todas as medições acima.
- No sandbox, a prévia de `dQw4w9WgXcQ` tocou normalmente (resolução 3/3 em ~1,7 s); o aviso anti-bot apareceu apenas em vídeos de terceiros que o YouTube recusa para o IP do datacenter — não é bug do aplicativo.
- Para reproduzir: `PALCO_YTDLP=<yt-dlp> ./scripts/benchmark_busca.sh 20` (defina `PALCO_YTDLP` se o yt-dlp não estiver no PATH).

## v1.2.0 — metadados do plugin (oEmbed)

O plugin precisa do título/canal do vídeo no momento em que o operador clica em "Adicionar à fila", sem esperar o yt-dlp (que leva ~1,3–1,5 s para iniciar). `YouTubeMetadata.quickFetch` consulta `https://www.youtube.com/oembed?url=...&format=json` por HTTP com timeout de 6 s e cai no fluxo normal (`quickFetchOrFallback`) se falhar.

| Operação | Tempo medido no sandbox |
|---|---|
| `POST /api/v1/queue` com `{"videoId":"dQw4w9WgXcQ"}` (oEmbed + entrar na fila) | **77 ms** |
| `POST /api/v1/queue` de um vídeo já na fila | ~15 ms (`200 already:true`, sem oEmbed) |
| `GET /api/v1/ping` (usado pelo plugin para achar a porta, 47810–47819) | < 5 ms |
