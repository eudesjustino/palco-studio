# Palco Studio 1.0.0

Aplicativo desktop em **Java 21 + JavaFX** para operar vídeos do YouTube em duas telas: a **tela do operador** (busca, fila, prévia, download e comando) e a **tela do show** (vídeo em tela cheia, sem nenhum controle). Pensado para a sonoplastia de igreja: buscar é como pesquisar no próprio YouTube (miniaturas, rolagem infinita), a prévia abre num modal flutuante sobre a tela do operador e a aba **Ao vivo** mostra e controla exatamente o que está no telão — o mesmo quadro, quadro a quadro, porque o vídeo é decodificado uma única vez.

**Versão 1.0.0 — primeira e atual versão.** É a versão publicada no GitHub, com todas as funcionalidades abaixo.

O pacote para **Windows 64 bits** já vem com Java 21 (Temurin JRE), JavaFX, VLC 3.0.21 portátil, yt-dlp, ffmpeg e QuickJS (o runtime de JavaScript que o YouTube passou a exigir) — não é preciso instalar nada.

![Tela Ao vivo com o mesmo quadro do show](docs/screenshots/03-ao-vivo.png)

## Baixar

Tudo fica na página de releases: **[github.com/eudesjustino/palco-studio/releases](https://github.com/eudesjustino/palco-studio/releases)** (release **v1.0.0**).

| Arquivo | Para quê |
|---|---|
| [`PalcoStudio-Windows-x64.zip`](https://github.com/eudesjustino/palco-studio/releases/download/v1.0.0/PalcoStudio-Windows-x64.zip) (~193 MB) | Pacote pronto para Windows 64 bits. Extraia o ZIP e abra **`Palco Studio.exe`** (ou `Iniciar Palco Studio.bat`). |
| [`PalcoStudio-Linux-x64.zip`](https://github.com/eudesjustino/palco-studio/releases/download/v1.0.0/PalcoStudio-Linux-x64.zip) (~18 MB) | Pacote para Linux x64 (usa Java 21 e VLC do sistema). Execute `./iniciar-palco-studio.sh`. |
| [`PalcoStudio-Plugin-1.0.0.zip`](https://github.com/eudesjustino/palco-studio/releases/download/v1.0.0/PalcoStudio-Plugin-1.0.0.zip) | Plugin do navegador Chrome/Edge (também vem na pasta `plugin/` do pacote). |
| [`PalcoStudio-1.0.0-fontes.zip`](https://github.com/eudesjustino/palco-studio/releases/download/v1.0.0/PalcoStudio-1.0.0-fontes.zip) | Código-fonte Maven + plugin. |

Os arquivos desta release são gerados automaticamente pelo GitHub Actions: a cada release publicada, o workflow [`release.yml`](.github/workflows/release.yml) compila o app, monta os pacotes e os anexa aqui (detalhes em [`LEIA-ME.md`](.github/workflows/LEIA-ME.md)).

No Windows: extraia o ZIP, abra a pasta e dê dois cliques em **`Palco Studio.exe`**. Se o Windows bloquear o arquivo (SmartScreen / Smart App Control), use **Propriedades → Desbloquear** antes de extrair ou execute `Get-ChildItem -Recurse | Unblock-File` na pasta; detalhes no `LEIA-ME-WINDOWS.txt`.

## Funcionalidades

**Tela do operador** (abre maximizada ao iniciar):

- **Buscar**: campo com sugestões (louvor, hino, adoração, instrumental, playback, corinho), resultados em linhas estilo YouTube (miniatura, título, canal, visualizações, duração) e **rolagem infinita** — a próxima página já vem pré-carregada. Canais e playlists são filtrados: só entram vídeos. Em cada linha: **Prévia** (modal no operador), **Tocar no show**, **+ Fila** e **copiar link**. O download é feito na tela **Fila**.
- **Prévia em modal flutuante**: o vídeo toca sobre a tela do operador, com play/pause, parar, volume, **barra de progresso arrastável** (o trilho claro mostra o que já foi carregado e o arrasto vai só até onde o vídeo foi baixado) e **Tocar no Show**, que manda o vídeo ao telão **continuando do mesmo ponto da prévia** (o show fica sincronizado com a prévia, em vez de voltar ao início). **Parar** para a prévia e deixa o botão ▶ pronto: um clique em ▶ (ou no próprio vídeo) toca o mesmo vídeo de novo do início, sem precisar escolher na Fila. Fechar o modal (X, Esc ou clique fora) para a prévia; a tela do show não é afetada.
- **Fila**: adicionar por **link** (miniatura e dados vêm sozinhos) ou por **arquivo do computador** (mp4, mkv, mov, webm…), sempre com opção de **título personalizado**; reordenar, remover (apaga o arquivo baixado, se houver), limpar, editar o título, prévia, tocar no show, copiar link, **baixar com progresso em %** (único lugar do app com o download) e tocar a sequência. Cada item mostra número, miniatura e etiquetas (TOCANDO AGORA, BAIXADO, ARQUIVO DO COMPUTADOR).
- **Ao vivo**: mostra **o mesmo quadro da tela do show** (com título, posição na fila e status) e todos os controles: pausar/continuar, anterior, próximo, barra arrastável, volume e **Encerrar show**; abaixo, “A seguir na fila”. No modo padrão (**quadro a quadro**) o vídeo é decodificado uma única vez e o mesmo quadro é desenhado nas duas telas, então a aba acompanha o show sem atraso e sem um segundo player; se esse modo não funcionar com algum vídeo, o app passa sozinho para o modo tradicional (um segundo player em espelho, no mesmo ponto do show, que pausa junto e se realinha quando a diferença passa de 0,7 s). Sem nada no ar, mostra apenas que nada está sendo reproduzido.
- **Administração**: monitores do operador e do show, abrir operador maximizado, show sempre no topo, avançar automaticamente (desligado por padrão), fechar ao terminar a fila, ocultar cursor, **Ao vivo quadro a quadro (recomendado)** (desligar usa o espelho com segundo player), qualidade máxima (720p–2160p), volume do show, imagem de espera do show, fade-out, plugin do navegador (ligar/desligar, porta, status, instruções, abrir pasta), binários do aplicativo (yt-dlp, QuickJS e ffmpeg — versão e **atualizar pelo próprio app**), busca, downloads (pasta com subpasta do dia), diagnóstico (status do VLC, pasta de dados) e salvar/restaurar. Os cookies do YouTube são mantidos automaticamente — não há item de cookies na Administração.
- **Créditos**: link no rodapé da barra lateral abre o modal com **IASD - Igreja Adventista do Sétimo Dia**, autor **Eudes Justino**, e-mail **eudesjustino@gmail.com** e a versão do app.

**Tela do show**: janela separada, sempre em tela cheia de verdade — cobre o monitor inteiro, **inclusive a barra de tarefas** (janela sem borda que reassume a tela cheia e o topo logo depois de abrir e ao receber o foco), sem botões, barras ou cursor. Só abre quando um vídeo é tocado e só é controlada pela tela do operador. **Esc não encerra nem sai da tela cheia**: o telão ignora a tecla e, se o sistema tentar tirá-lo da tela cheia, ele volta na hora; para encerrar, use **Encerrar show** na aba Ao vivo. Com operador e show **no mesmo monitor**, o telão fica na frente e o **Alt+Tab** leva à janela do operador para operar (pausar, avançar, volume…) e o Alt+Tab seguinte volta ao telão — a janela do operador não é mais puxada por cima do show.

**Reprodução (motor de vídeo)**:

- Online por padrão; se o vídeo já foi baixado, o arquivo local tem prioridade automática (vale para a prévia e para o show); arquivos do computador tocam direto do disco. O player é o VLC (via vlcj): **um único player** decodifica o vídeo do show e entrega cada quadro ao Palco pelos callbacks do libvlc (vmem); o app copia o quadro para uma imagem em memória e a mesma imagem é desenhada na tela do show e na aba **Ao vivo**. É o modo **quadro a quadro** (padrão, ligado em Administração): um decoder só, menos CPU e as duas telas sempre no mesmo instante.
- **Três buffers em rodízio (sem vídeo “quadriculado”)**: todo vídeo do app — show, aba Ao vivo, prévia do operador e, no modo reserva, o espelho — passa pelo mesmo sink `LiveFrames`, que mantém **três buffers** por quadro: um que está na tela (o JavaFX/GPU ainda pode estar lendo), um pronto para ir à tela e um que o VLC está escrevendo. O VLC nunca escreve no buffer que está sendo exibido, então não há mais quadros “quadriculados” (pedaços de dois quadros misturados) causados pela corrida entre a escrita do VLC e a leitura da interface.
- **Reserva automática (modo tradicional)**: se o VLC não entregar quadros em 2,5 s depois de começar a tocar (ou a opção “Ao vivo quadro a quadro” estiver desligada), o app refaz a reprodução do show no modo tradicional — um player alimenta a tela do show e um segundo player em espelho alimenta a aba Ao vivo, no mesmo ponto, pausando junto e se realinhando quando a diferença passa de 0,7 s (os dois também pelos três buffers). O operador não precisa fazer nada; o log registra “modo quadro a quadro (decodificação única)” ou “modo tradicional (player + espelho)”.
- **Reprodução online pelo relay local (buffer do próprio app)**: tocar no show ou na prévia é sempre em tempo real, mas quem fala com o YouTube é o Palco, não o VLC. Cada stream remoto (vídeo e, no DASH, o áudio) é baixado pelo app com User-Agent de navegador, `Range` e reconexão automática para um buffer local (`tmp/relay`), e o VLC lê de `http://127.0.0.1:<porta>/r/<sessão>/v` (e `/a`) como se fosse um arquivo. O vídeo começa assim que os primeiros bytes chegam ao buffer — o resto continua baixando enquanto toca, até 32 MB à frente; se a conexão cair no meio, o relay reconecta de onde parou sem o VLC perceber; arrastar a barra reinicia o download direto no ponto pedido (sem baixar o trecho intermediário). A escada de tentativas continua: (1) perfil padrão (DASH: vídeo + áudio em faixas separadas) e (2) MP4 H.264 único; esgotadas, aparece o aviso “Não foi possível tocar “Título” online. Verifique a conexão ou baixe o vídeo pela Fila para tocar do arquivo baixado.”. **O app nunca baixa o vídeo sozinho**: o download para a pasta de downloads só acontece pelo botão BAIXAR da Fila — o buffer do relay é temporário (apagado ao trocar de vídeo), com exceção dos itens da Fila, cujo buffer fica guardado como cache de reprodução (veja abaixo); e, quando o vídeo está baixado, tocar (na prévia ou no show) usa o arquivo baixado automaticamente.
- **Início em até 1 s (conexões em paralelo)**: se a primeira conexão não responde em 400 ms, o relay abre uma segunda em paralelo no endereço alternativo do mesmo formato e vale a que entregar os primeiros bytes primeiro; cada formato tem mais de um endereço (pedidos em paralelo ao yt-dlp, mesmo container/altura) e, se um for recusado (403/404/410/416) ou cair, o próximo entra no lugar sem trocar de formato.
- **Link expirado no meio do vídeo**: esgotados os endereços depois que o vídeo já começou, o relay pede endereços novos ao yt-dlp (mesma qualidade) e continua do byte exato onde parou — o VLC não percebe; se precisar trocar de formato, o show e a prévia retomam do ponto em que estavam, não do início.
- **Qualidade adaptativa nos dois sentidos**: a cada 1 s o app mede a velocidade real do download, o que a qualidade atual precisa e o buffer à frente, e registra no log a cada 10 s a validação da rede (`rede validada — 320 KB/s, precisa de 150 KB/s (2,1x), buffer à frente 18 s, qualidade 720p — rede boa`). Rede apertada (velocidade menor que a necessária e buffer abaixo de 6 s por 2 s seguidos): desce 1080 → 720 → 480 → 360 mantendo a posição (até 3 quedas). Rede sobrando (velocidade ≥ 2× o necessário e buffer à frente ≥ 15 s por 3 s, com pelo menos 20 s de vídeo pela frente): sobe 360 → 480 → 720 → 1080 → 1440 → 2160 (até o limite da Administração, no máximo 2 subidas) mantendo a posição. Cada mudança aparece no log (`qualidade adaptativa — rede sobrando; subindo para 720p e retomando de 12345 ms`). A velocidade medida escolhe a qualidade inicial do próximo vídeo.
- **Fila pré-carregada e buffer guardado como cache (não é download)**: todo vídeo que entra na Fila já é pré-carregado em segundo plano (até 30 s de espera pelo runtime de JavaScript; log `Fila: pré-carga de X pronta`), então abrir na prévia ou tocar no show começa quase instantâneo. Depois que o vídeo toca, o buffer baixado dele fica guardado em `tmp/buffer` (cache de reprodução: até 4 GB, o menos usado sai primeiro; `-Dpalco.buffer.maxBytes=N` muda o limite) — tocar de novo não baixa nada outra vez (log `pré-carga aproveitada — 17.2 MB já no buffer`). Remover o vídeo da Fila apaga o buffer dele. O arquivo baixado pela Fila (pasta de downloads) continua sendo outra coisa.
- **Vigia de início de 6 s**: se o player aceita o stream mas nada é lido (nem o relay baixa bytes novos) por 6 s, conta como falha e a escada continua; um stream lento que está carregando não é interrompido.
- **Sem travamentos**: os comandos do VLC (pausar, retomar, arrastar a barra, volume) rodam numa fila própria de cada player, fora da thread da interface, e o player novo só é criado depois que o anterior termina de ser liberado. Parar e liberar um player acontecem sempre em sequência, na mesma fila (nunca stop e release ao mesmo tempo, de duas threads), para o VLC não ficar num estado em que nenhum vídeo seguinte toca. Se o arquivo (baixado ou do computador) falhar ao abrir, o app reabre uma vez com um player novo antes de avisar — e o aviso diz se falhou o arquivo local ou o online.
- **Fade-out no fim de todo vídeo (configurável na Administração)**: nos últimos instantes de qualquer vídeo — prévia, tela do show, aba Ao vivo e espelho — o som e a imagem caem suavemente até zero e o quadro final fica preto, sem corte seco (o fade acompanha clipes curtos: nunca passa da metade da mídia). O tempo fica em **Administração → “Fade-out (fim dos vídeos e encerramento do show)”**: “Fade no fim do vídeo (ms)” (padrão 1500 = 1,5 s) e “Fade ao encerrar o show (ms)” (padrão 700 = 0,7 s); 0 desliga. **Encerrar show** (o botão X da aba Ao vivo) e a tecla **Esc** (no telão ou na aba Ao vivo) usam o fade de encerramento antes de fechar o telão.
- **Imagem de espera do show (Administração → Tela do show)**: escolha uma imagem (PNG, JPG, GIF ou BMP) para aparecer no telão enquanto o vídeo carrega depois de “Tocar no show”; sem imagem — o padrão — a tela fica preta. O botão “Tela preta” volta ao padrão; a imagem só é trocada ao salvar e o log registra `Imagem de espera do show: …`.
- **Volume do show e da prévia lembrados**: o volume e o mudo do show (aba Ao vivo) e o volume da prévia (modal) ficam gravados em `settings.json` e valem já na primeira reprodução — o áudio inicia no volume certo (log `Show vidX: VLC aceitou o stream (volume 46%, mudo)`).
- **Diagnóstico da qualidade e do runtime de JavaScript no log**: cada chamada ao yt-dlp registra o runtime de JavaScript usado (`Runtime JS chamado: node, quickjs:…/qjs — yt-dlp -f …`), a validação da rede e cada mudança de qualidade (para mais ou para menos).
- **Runtime de JavaScript para o YouTube (QuickJS embutido no aplicativo)**: o YouTube passou a exigir um runtime de JS para liberar todos os formatos; sem ele o yt-dlp só via storyboards e o app mostrava o erro cru “Requested format is not available”. O **QuickJS** (quickjs-ng v0.19.0, ~2 MB) vai **embutido no próprio aplicativo** para Windows x64, Linux x64 e Linux arm64: na primeira execução o app o instala em `bin\qjs.exe` (Windows) ou `bin/qjs` (Linux) ao lado do executável (ou em `bin/` na pasta de dados, se a do app não for gravável), **sem precisar de internet**, e passa a usá-lo sozinho (`--js-runtimes quickjs:<caminho>`); Deno, Node.js ou Bun instalados no computador são aproveitados antes. Se o recurso não existir para a plataforma (macOS) ou não executar, o app baixa o mesmo arquivo do GitHub (com novas tentativas automáticas). O log mostra “QuickJS embutido no aplicativo …”, “QuickJS instalado em …” e “Runtime de JavaScript para o YouTube: quickjs:…”. Se ainda assim um vídeo falhar por formato, o aviso é uma frase clara dizendo para atualizar o yt-dlp na Administração.
- **Binários do aplicativo (Administração → Gerenciar binários...)**: um modal lista yt-dlp, QuickJS e ffmpeg com a **pasta**, a **versão** e a situação de cada um, e um botão **Atualizar** (ou **Instalar**, se faltar) que consulta a última versão publicada, baixa, valida o executável (`--version`) e só então substitui o binário atual. O botão **Versões...** lista as versões publicadas (a primeira é a última) num seletor: escolha uma e clique em **Instalar versão** para instalar aquela versão específica, mesmo que seja mais antiga (yt-dlp e QuickJS vêm das releases do GitHub; o ffmpeg, dos builds do BtbN, a última e os builds diários). **Abrir pasta** mostra onde o arquivo está; a pasta e a versão são relidas sozinhas ao abrir o modal e depois de cada ação. O ffmpeg é opcional para tocar (o pacote Windows já o traz); no Windows a atualização vem do gyan.dev (essentials) e no Linux dos builds do BtbN (ffmpeg + ffprobe).
- **Novas tentativas automáticas em toda ação de rede** (`br.com.palco.core.Net`): buscas e continuações do YouTube (InnerTube), miniaturas, metadados do plugin (oEmbed), consulta de versão e download do yt-dlp, do QuickJS e do ffmpeg — todas repetem até 3 vezes (2 no caso de miniaturas) com espera crescente (0,5 s → 1,5 s → 3 s, com variação aleatória) quando a conexão cai, o servidor responde 408/429/5xx ou o arquivo chega incompleto; erro definitivo (404, 403) não é repetido. Só depois de esgotar as tentativas o erro aparece ao operador, como antes; o log registra `[net] … tentativa 1 de 3 falhou (…); nova tentativa em … ms`. O relay de vídeo/áudio já reconecta sozinho (até 6 retomadas com `Range` e vigia de travamento de 8 s) e o yt-dlp repete os downloads internamente.
- **Prévia nunca fica presa em “Tentando outro formato de vídeo...”**: o vigia da prévia só para quando a prévia realmente começa (o tempo anda ou chegam quadros), um fim de mídia durante o carregamento conta como falha e cada tentativa tem prazo de 100 s; passou disso, o app desiste daquela tentativa, tenta o próximo formato e, se todos falharem, mostra o aviso em vez de ficar carregando para sempre.
- **Erro não deixa quadro antigo**: ao parar, encerrar ou dar erro, a imagem da prévia, do show e da aba Ao vivo é apagada (nada de quadro congelado atrás do aviso); quadros atrasados que cheguem depois de Parar ou de um erro são ignorados.
- **Vale sempre o último pedido**: ao pedir outro vídeo, o pedido anterior é descartado na hora — a resolução do yt-dlp em andamento é encerrada (o processo é morto em vez de continuar consumindo rede) e o player antigo é solto antes do novo começar. Clicar de novo no mesmo vídeo que já está tocando ou carregando não reinicia nada (na prévia, o clique só retoma se estiver pausada). Se o VLC avisar “fim” muito antes do fim real do vídeo (o stream caiu no meio), o show não é encerrado: o app retoma do ponto em que o show começou (repetindo a tentativa em modo seek quando o show veio da prévia, ou tentando outro formato). Cada show começa sem estado do anterior (um erro de resolução online não cai mais no “reabrindo o arquivo local” do show passado).
- **Abre rápido**: o primeiro item da fila já é resolvido ao abrir o app, cada linha da fila ao passar o mouse, o próximo vídeo da fila é preparado enquanto o atual toca, e a tela do show abre no instante do clique. No caminho online o VLC abre o relay imediatamente e aguarda os primeiros bytes dentro do próprio relay, de modo que o tempo de abertura do player corre em paralelo com o tempo de rede. A JVM usa G1 com 768 MB de heap. O relay ainda abre uma segunda conexão em paralelo se a primeira não responder em 400 ms e aproveita a pré-carga do próximo item da fila (6 MB).
- **Download**: yt-dlp + ffmpeg (até 1080p, vídeo e áudio juntos num único MP4), progresso em porcentagem, cancelar, e pasta configurável com subpasta do dia (`2026-12-25`). Ao remover o item ou limpar a fila, o arquivo baixado é apagado.
- **Cookies automáticos**: o app mantém sozinho um arquivo de cookies próprio (`cookies.txt` na pasta de dados), exportado do navegador padrão do computador (Chrome, Edge, Firefox, Brave, Opera, Vivaldi ou Chromium) pelo próprio yt-dlp, sem o usuário configurar nada. O arquivo vale por 20 minutos e é renovado antes de resolver um link; se o navegador não devolver cookies, o arquivo anterior é mantido. Basta manter o navegador padrão com a conta do YouTube conectada.
- **Link recusado (403/410) — escada de acesso**: quando o servidor de vídeo recusa o link, o app tenta de novo sozinho, em ordem: (1) renova os cookies do navegador e resolve de novo; (2) pede o link ao yt-dlp com outro cliente do YouTube (`default,-tv_samsung`, depois `web_safari`, depois `mweb`); só então desiste, com a mensagem “O YouTube recusou o link de … (HTTP 403), mesmo depois de tentar com os cookies do navegador e com outros clientes. Baixe o vídeo pela Fila para tocar do arquivo baixado.” A escada vale para o show e para a prévia.
- **Cabeçalhos do cliente no relay**: o yt-dlp informa a URL e os cabeçalhos (`http_headers`) do cliente que gerou o link, e o relay local repete esses cabeçalhos (User-Agent, Referer etc.) em cada pedido ao servidor — vídeo e áudio, inclusive na pré-carga da fila.
- **Qualidade igual à do YouTube**: o perfil padrão pede ao yt-dlp a **maior qualidade disponível em DASH** (vídeo e áudio em faixas separadas) até o máximo da Administração: até 1080p vem primeiro o H.264 em MP4 + áudio m4a (`137+140`), acima disso o melhor que o YouTube oferecer (VP9/AV1; 2160p = `401+140`); o arquivo único progressivo — que no YouTube para em 720p e em muitos vídeos só existe em 360p — fica como último recurso, só para o vídeo sem faixas separadas. O relay continua segurando o pedido do VLC até os primeiros bytes de cada faixa, então a qualidade maior não atrasa o início. A **troca de qualidade** (manual na aba Ao vivo ou automática) usa o mesmo plano de acesso que fez o vídeo tocar; se o servidor recusar o link da nova qualidade (403/410), o app sobe um passo na escada de acesso (cookies renovados → outro cliente do YouTube) e prepara de novo, com o vídeo ainda no ar.
- **Tocar no Show com a prévia no ar — só a tela muda**: se a prévia já está tocando aquele vídeo online, "Tocar no Show" não resolve o vídeo de novo nem abre outro stream: o show **assume a mesma sessão do relay** (mesmo buffer, mesmo download) e começa do ponto em que a prévia está. O plano de acesso, a qualidade e a recuperação de link expirado passam para o show, e a qualidade manual do show continua valendo (troca preparada logo depois, se for diferente). Fora disso (outro vídeo, prévia de arquivo local, prévia parada ou ponto à frente do que a prévia já tocou), o show resolve e abre o stream como antes.
- **Miniaturas**: baixadas só quando o vídeo aparece num resultado ou entra na fila, com cache em disco (`thumbnails\`) limpo sozinho (14 dias sem uso, ou acima de 800 imagens / 60 MB).
- **Diagnóstico**: `logs/palco.log` (na pasta de dados do app) registra cada tentativa de prévia e show, o tempo até começar a tocar, falhas, downloads e, pelo vigia de interface, `[ui] Interface travada há N ms` com as pilhas das threads JavaFX.

**Fila entre execuções**: a fila é salva em `queue.json` a cada alteração e restaurada na abertura seguinte (ordem, títulos personalizados e selo BAIXADO). A seleção do show (item “TOCANDO AGORA”) não é restaurada — o operador escolhe de onde começar.

## Plugin do navegador (Fila do YouTube)

Subprojeto em `plugin/` (Manifest V3, sem dependências nem compilação), para **Chrome e Edge**:

1. Extraia o pacote do Palco Studio (a pasta `plugin` já vem ao lado do executável) ou descompacte o `PalcoStudio-Plugin-1.0.0.zip` da [release](https://github.com/eudesjustino/palco-studio/releases/tag/v1.0.0).
2. Abra `chrome://extensions` (ou `edge://extensions`), ligue o **Modo do desenvolvedor** e clique em **Carregar sem compactação** → escolha a pasta `plugin`.
3. Com o Palco Studio aberto, abra um vídeo no YouTube: o botão **“Adicionar à fila”** aparece ao lado de curtir/compartilhar. O ícone do plugin na barra do navegador mostra a fila (só vídeos do YouTube) e permite remover itens.

O plugin conversa com o app por `http://127.0.0.1:47810/api/v1/...` (loopback; portas 47810–47819). Rotas: `GET /ping`, `GET /queue`, `POST /queue` (`{"url"}` ou `{"videoId"}`, opcional `"title"`), `DELETE /queue/{videoId}`. Em **Administração → Plugin do navegador** há o liga/desliga, a porta, o status e o botão para abrir a pasta. Se o Palco Studio não estiver aberto (ou a conexão cair), o painel do plugin mostra a tela **“Palco Studio está fora do ar”** com o que fazer, o botão **Tentar de novo** e reconexão automática a cada 2,5 s; quando o app responde, avisa “Palco Studio conectado”. Detalhes, contrato da API e instruções em [`plugin/README.md`](plugin/README.md).

## Capturas

| | |
|---|---|
| ![Busca com scroll infinito](docs/screenshots/01-busca-scroll-infinito.png) Busca estilo YouTube com scroll infinito | ![Prévia em modal](docs/screenshots/02-previa-modal.png) Prévia em modal flutuante, com barra arrastável |
| ![Fila](docs/screenshots/04-fila.png) Fila com título personalizado e arquivo do computador | ![Tela do show](docs/screenshots/05-tela-do-show.png) Tela do show fullscreen, sem controles |
| ![Ao vivo](docs/screenshots/03-ao-vivo.png) Ao vivo: o mesmo quadro do show e os controles | ![Administração](docs/screenshots/06-administracao.png) Administração |
| ![Adicionar vídeo](docs/screenshots/07-adicionar-video.png) Adicionar por link ou arquivo do computador | |
| ![Plugin no YouTube](docs/screenshots/09-plugin-youtube.png) Plugin: botão "Na fila do Palco" no YouTube | ![Plugin: painel da fila](docs/screenshots/08-plugin-popup.png) Plugin: painel com o vídeo aberto e a fila (só YouTube) |
| ![Créditos](docs/screenshots/10-creditos.png) Modal de créditos no rodapé da barra lateral | |

## Arquitetura (resumo)

```
br.com.palco
├── Launcher / PalcoApp        entrada JavaFX, splash screen, boot assíncrono, fontes, ícone, posição e shutdown
├── AppContext                 composição das dependências (injeção manual)
├── core                       AppInfo (versão/créditos), AppPaths, AppSettings, SettingsStore, ProcessRunner
├── domain                     Video, SearchOutcome, DownloadRecord, ScreenOption
├── search                     SearchService, SearchPage, InnerTubeSearchProvider (API do
│                              YouTube), YtDlpSearchProvider (reserva) — porta SearchProvider
├── media                      PlaybackService, PlayerSession, BufferTracker, VlcEngine, LiveFrames,
│                              ShowWindow, YtDlpStreamResolver, ResolvedStream, StreamResolver
├── download                   DownloadService, DownloadStore, DownloadHandle
├── playlist                   PlaylistService (fila observável), QueueStore (queue.json)
├── api                        LocalApiServer (API local 127.0.0.1 do plugin do navegador)
├── thumbnail                  ThumbnailService (cache em disco)
├── ytdlp                      YtDlp, YouTubeLinks, YouTubeMetadata (yt-dlp e oEmbed rápido)
└── ui                         MainWindow, SearchView, QueueView, PlayerView (Ao vivo),
                               PreviewModal, AdminView, VideoCard, SeekBar, ToggleSwitch,
                               Icons, Ui, app.css
```

O **plugin do navegador** é um subprojeto à parte (`plugin/`: manifest, service worker, content script, popup e ícones) que usa a `LocalApiServer` como porta de entrada; o app não depende dele para funcionar. O projeto segue SOLID com portas e adaptadores: `SearchProvider` (API direta do YouTube com reserva yt-dlp), `StreamResolver` (yt-dlp), `DownloadService` e `ThumbnailService`; os serviços são injetados via construtor a partir do `AppContext` (inversão de dependência), o que permite testar busca, fila, links e configurações com stubs. A UI usa JavaFX Properties/Observables como mecanismo de notificação (Observer): o `LiveFrames` publica a imagem do quadro atual e as duas telas a observam (Observer), `PlaybackService` centraliza o estado de reprodução (prévia, show e, no modo tradicional, o espelho — padrão State, com a estratégia de exibição quadro a quadro ou espelho) e `MainWindow` atua como fachada de navegação e de modais. Detalhes em [`docs/ARQUITETURA.md`](docs/ARQUITETURA.md).

## yt-dlp x NewPipeExtractor

O pacote inclui ainda o **ffmpeg** (`bin\ffmpeg.exe` no Windows), usado pelo yt-dlp para juntar vídeo e áudio nos downloads. O **yt-dlp** é o provedor de resolução de stream e download: é um único executável, mantido ativamente, e já entrega a resolução de formatos e o download com o mesmo binário. Na **busca**, o app consulta primeiro a API interna do YouTube (InnerTube, a mesma do site) por HTTP, que responde em ~0,6 s por página e devolve o token de continuação da página seguinte; o yt-dlp (`ytsearch{end}:` com `--playlist-start`) continua como reserva automática. O NewPipeExtractor é uma biblioteca Java que extrai os dados diretamente das páginas do YouTube; exigiria mais código de integração, um cliente HTTP e acompanhamento das mudanças de página, sem ganho de velocidade relevante. Medições e critérios em [`docs/BENCHMARK_BUSCA.md`](docs/BENCHMARK_BUSCA.md); o script `scripts/benchmark_busca.sh` reproduz os números de busca.

## Desenvolvimento

Requisitos: JDK 21, Maven 3.8+, VLC 3 (para tocar vídeos) e yt-dlp no PATH (ou `PALCO_YTDLP`).

```bash
mvn test                 # 212 testes unitários (busca, buffer, quadro (LiveFrames), fade-out (FadeOut), runtime de JavaScript (QuickJsAsset, YtDlpJsLog), binários (BinaryManager), retentativas de rede (Net), download, miniaturas, fila, fila persistente, API local, links, paths, settings, stream, processos, relay e resiliência da reprodução online (RelayResilience), buffer da fila como cache (BufferStore, BufferCache), imagem de espera do show (ShowIdleImage), telemetria/qualidade do show (ShowTelemetry, PlayerViewQuality), cookies automáticos (AutoCookies) e acesso ao link — cabeçalhos, planos e recusa 403/410 (LinkAccess))
mvn -DskipTests package  # gera o jar em target/ (palco-studio-*.jar) e target/lib
(cd plugin && bash build.sh)  # gera dist/plugin/PalcoStudio-Plugin-*.zip e copia plugin/ para os pacotes
mvn -q -DskipTests compile
DISPLAY=:99 java -Dpalco.home=$PWD -Dprism.order=sw \
  -cp "target/classes:target/lib/*" br.com.palco.Launcher
```

Propriedades úteis: `-Dpalco.home=<pasta do app>`, `-Dpalco.dataDir=<pasta de dados>` (padrão `~/.palco-studio`), `PALCO_YTDLP`, `PALCO_DATA_DIR`, `PALCO_HOME`. No Linux, para testar em tela virtual: `Xvfb :99 -screen 0 1600x1000x24 &` e `DISPLAY=:99 openbox &`.

O pacote Linux (`dist/PalcoStudio-Linux-x64`) usa o Java 21 e o VLC do sistema: `./iniciar-palco-studio.sh`.

## Estrutura do pacote Windows

```
PalcoStudio-Windows-x64/
├── Palco Studio.exe           iniciador nativo com ícone (sem console)
├── Iniciar Palco Studio.bat   iniciador alternativo (javaw)
├── LEIA-ME-WINDOWS.txt        manual do usuário
├── app/palco-studio-*.jar + app/lib/ (14 jars: JavaFX 21.0.13 win, vlcj, JNA,
│                                           Jackson, SLF4J)
├── plugin/                    plugin do navegador (Chrome/Edge) — carregar sem compactação
├── runtime/                   Eclipse Temurin JRE 21 (x64)
├── vlc/                       VLC 3.0.21 portátil (x64)
├── bin/yt-dlp.exe             yt-dlp
├── bin/ffmpeg.exe             ffmpeg
└── licencas/
```

O launcher nativo (`packaging/launcher/launcher.c`) foi compilado com mingw-w64 e embute o ícone e a versão do produto; o fonte acompanha o repositório.

O QuickJS (runtime de JavaScript exigido pelo YouTube, quickjs-ng v0.19.0) vai embutido no próprio aplicativo (Windows x64, Linux x64 e Linux arm64): na primeira execução é instalado em `bin\qjs.exe` ao lado do executável (ou `bin/qjs` no Linux), sem internet. Se o arquivo faltar ou não executar, o app baixa o mesmo QuickJS do GitHub. No pacote Windows, yt-dlp e ffmpeg continuam em `bin\`; no Linux o yt-dlp vem em `bin/yt-dlp` e o ffmpeg pode ser instalado pelo gerenciador de binários (Administração).

Miniaturas: a imagem só é baixada quando o vídeo aparece num resultado de busca ou entra na fila e ainda não existe em cache; o cache em disco (`thumbnails\`) é limpo sozinho — sai o que ficou mais de 14 dias sem uso e, se passar de 800 imagens / 60 MB, as mais antigas são apagadas (o `ThumbnailService` roda essa limpeza ao iniciar e a cada 6 horas).

Dados do usuário no Windows: `%USERPROFILE%\.palco-studio\` (`settings.json`, `queue.json` — a fila salva —, `downloads\`, `downloads.json`, `thumbnails\`, `logs\`). Os vídeos baixados ficam em `downloads\<data do dia>\` (ou na pasta escolhida na Administração, também com a subpasta do dia).

## Limitações conhecidas

- A reprodução **online** depende do yt-dlp e do YouTube: em redes de datacenter/VPN o YouTube costuma pedir verificação anti-bot; o app já usa sozinho os cookies do navegador padrão do computador (arquivo `cookies.txt` mantido automaticamente) e, se o servidor recusar o link, repete com os cookies renovados e com outros clientes do YouTube antes de avisar. Se ainda falhar, atualize `bin\yt-dlp.exe` (Administração → Gerenciar binários) ou baixe o vídeo pela Fila. Vídeos baixados e arquivos do computador tocam offline sem essa dependência. O runtime de JavaScript vai embutido no aplicativo e é instalado em `bin\qjs.exe` na primeira execução, sem internet; se aparecer “Requested format is not available”, use Administração → Gerenciar binários → Atualizar no yt-dlp e reinicie o app (o log registra `Runtime de JavaScript para o YouTube: quickjs:...`).
- O sandbox de desenvolvimento é Linux ARM64 e não executa binários Windows; o pacote Windows foi validado por estrutura, classpath, versões dos jars (JavaFX `win`, nativos `win-x64`) e pelo mesmo conjunto de classes/bibliotecas executado no pacote Linux. O teste final em uma máquina Windows real é recomendado.
- A aba **Ao vivo quadro a quadro** (decodificação única, três buffers) foi validada no pacote Linux, com vídeo online e arquivo local, junto com o modo tradicional (espelho); se o modo quadro a quadro não funcionar em algum vídeo ou máquina, o app passa sozinho ao modo tradicional (espelho com segundo player), e a opção pode ser desligada em Administração.
- O plugin foi testado no sandbox com Chromium 156 real (botão na página do YouTube, popup, remoção, app fechado e troca de porta); vale confirmar uma vez no Chrome/Edge de um Windows real.
- Não há assinatura de código no executável (o SmartScreen/Smart App Control pode exibir aviso na primeira execução; "Mais informações → Executar assim mesmo" ou desbloquear os arquivos).

## Licenças

O código do Palco Studio acompanha a entrega; as bibliotecas de terceiros mantêm suas licenças (VLC GPLv2+, OpenJFX e Temurin GPLv2 com Classpath Exception, vlcj GPLv3, yt-dlp Unlicense, Jackson/SLF4J/JNA Apache 2.0 ou LGPL 2.1). Consulte `licencas/` no pacote.
