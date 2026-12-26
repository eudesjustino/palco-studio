# Palco Studio 1.2.2

Aplicativo desktop em **Java 21 + JavaFX** para operar vídeos do YouTube em duas telas: a **tela do operador** (busca, fila, prévia, download e comando) e a **tela do show** (vídeo em tela cheia, sem nenhum controle). Pensado para a sonoplastia de igreja: buscar é como pesquisar no próprio YouTube (miniaturas, rolagem infinita), a prévia abre num modal flutuante sobre a tela do operador e a aba **Ao vivo** mostra e controla exatamente o que está no telão.

O pacote para **Windows 64 bits** já vem com Java 21 (Temurin JRE), JavaFX, VLC 3.0.21 portátil e yt-dlp — não é preciso instalar nada.

![Tela Ao vivo com o espelho do show](docs/screenshots/03-ao-vivo.png)

## Entrega

Os pacotes também são publicados no GitHub: **[github.com/eudesjustino/palco-studio/releases](https://github.com/eudesjustino/palco-studio/releases)** (release **v1.0.0**, com os ZIPs do Windows, do Linux, do plugin e dos fontes).

| Artefato | Caminho |
|---|---|
| Pacote Windows x64 pronto para uso (ZIP) | `dist/PalcoStudio-Windows-x64.zip` |
| Pacote Linux x64 para teste local (ZIP) | `dist/PalcoStudio-Linux-x64.zip` |
| Plugin do navegador Chrome/Edge (ZIP) | `dist/plugin/PalcoStudio-Plugin-1.2.2.zip` (ou a pasta `plugin/` ao lado do executável) |
| Código-fonte Maven + plugin (ZIP) | `dist/PalcoStudio-1.2.2-fontes.zip` |
| Manual do usuário Windows | `dist/PalcoStudio-Windows-x64/LEIA-ME-WINDOWS.txt` |
| Plugin: como instalar e API | `plugin/README.md` |
| Arquitetura | `docs/ARQUITETURA.md` |
| Benchmark de busca e resolução | `docs/BENCHMARK_BUSCA.md` |

No Windows: extraia o ZIP, abra a pasta e dê dois cliques em **`Palco Studio.exe`** (ou em `Iniciar Palco Studio.bat`). Se o Windows bloquear o arquivo (SmartScreen / Smart App Control), use **Propriedades → Desbloquear** antes de extrair ou execute `Get-ChildItem -Recurse | Unblock-File` na pasta; detalhes no `LEIA-ME-WINDOWS.txt`.

## Novidades da 1.2.2

- **Corrigido: o aplicativo travava ao tocar a prévia (e em outras horas)**. O VLC responde aos comandos de pausar, retomar, arrastar a barra e mexer no volume pela mesma thread que carrega o vídeo; enquanto ela está ocupada (conectando, enchendo o buffer ou logo depois de fechar um vídeo) a chamada fica esperando — e prendia a interface inteira (nos testes, mais de um minuto parada no mesmo ponto). Agora esses comandos vão para uma fila própria de cada player e nunca rodam na thread da interface: pausar, retomar e arrastar a barra respondem na hora, mesmo com o vídeo ainda carregando.
- **O player novo só é criado depois que o anterior termina de ser liberado**. Antes, criar um player enquanto o VLC ainda liberava o outro deixava o novo "tocando no vazio": o vídeo ficava em 0:00 e, no Windows, sem áudio. A liberação roda em segundo plano e o app espera por ela (no máximo 1,5 s) antes de abrir o player seguinte.
- **Carrega mais rápido**: a escada de reprodução passou a ter duas tentativas online (perfil padrão com User-Agent de navegador e, se falhar, um MP4 H.264 compatível) e só depois o download; o vigia de início caiu de 25 s para **6 s** e agora olha os **bytes lidos** — um stream lento que está carregando não é interrompido, mas um que não lê nada em 6 s já cai para a próxima tentativa. O primeiro item da fila é resolvido em segundo plano assim que o app abre, e cada linha da fila é pré-resolvida ao passar o mouse.
- **Menos pausas da interface**: a JVM dos iniciadores (`Palco Studio.exe`, `.bat` e o script do Linux) passou a usar **G1** com heap de **768 MB** (`-Xms128m -Xmx768m -XX:+UseG1GC -XX:MaxGCPauseMillis=40 -XX:ReservedCodeCacheSize=128m`) no lugar do SerialGC com 512 MB, geração jovem de 64 MB e compilação só em C1 — as coletas de lixo e a compilação em segundo plano deixaram de dar aquelas travadas curtas na interface.
- **Áudio do show ao abrir a aba "Ao vivo"**: a aba "Ao vivo" é um espelho **mudo** do telão (o som sai pelo player do show, para não duplicar). Com o player do show sempre criado depois da liberação do anterior e os comandos fora da thread da interface, o som continua tocando ao clicar em **Tocar no show** na busca e logo abrir a aba.
- **Log de tempos e vigia de interface**: o log (`logs/palco.log`) agora registra "começou a tocar N ms após o pedido (tentativa X)", "o vídeo não começou a tocar (sem leitura nova há N s)" e, pelo vigia de interface, `[ui] Interface travada há N ms` com as pilhas das threads JavaFX/QuantumRenderer (e "Interface voltou a responder após N ms"). Se algo ainda travar, o log mostra a linha exata.
- **Plugin: tela amigável quando o Palco está fora do ar**: se o aplicativo não estiver aberto (ou a conexão cair), o popup mostra **"Palco Studio está fora do ar"** com o passo a passo, o botão **Tentar de novo** e reconexão automática a cada 2,5 s; quando o app responde, avisa "Palco Studio conectado — a fila está atualizada".

## Novidades da 1.2.1

- **Corrigido: vídeo que o VLC recusava não toca mais — inclusive os adicionados pelo plugin do navegador**. O sintoma era o aviso "Não foi possível reproduzir a prévia. Verifique a conexão ou tente baixar o vídeo." / "Não foi possível reproduzir este vídeo..." mesmo com o link resolvido: o YouTube entrega ao app URLs que o VLC (que se apresenta como `VLC/3.0.21`) recusa com 403, ou formatos que ele não abre. Agora, quando o VLC recusa um vídeo, o Palco tenta de novo automaticamente, nesta ordem: (1) o perfil padrão; (2) **URLs novas com User-Agent e Referer de navegador** (Chrome) — o caso mais comum do 403; (3) **formato compatível**: um único arquivo MP4 com H.264 + AAC (até 720p), que o VLC 3 abre sempre, sem DASH nem codecs novos; (4) se nada tocar online, **baixa o vídeo e toca do arquivo local** (com o progresso no aviso e no overlay). Vale para a prévia e para a tela do show.
- **Vídeos que "travavam" no carregamento**: se o VLC aceita o stream mas o vídeo não começa a andar em 25 s (fica em "Carregando..." para sempre), isso conta como falha e a mesma escada entra em ação — em vez de ficar parado no carregamento, o app troca de perfil, de formato ou baixa o vídeo.
- **No show, o download de reserva entra no ar sozinho**: quando o vídeo só toca baixado, a tela do show permanece aberta mostrando "Baixando para tocar do arquivo... N%" e, ao terminar, o vídeo começa automaticamente. Se o download falhar ou for cancelado, a tela fecha com o aviso do motivo.
- **O aplicativo não congela mais ao trocar de vídeo, repetir tentativa ou fechar o show**: o `stop`/`release` do VLC espera a conexão de rede encerrar e podia prender a interface por vários segundos (justamente nos vídeos problemáticos, que precisam de mais tentativas). Agora a parada e a liberação dos players (prévia, show e espelho) rodam em segundo plano; a interface responde na hora. No fechamento do app a espera é limitada a 3 s.
- **Menos trabalho para o computador durante o show**: o espelho do show (segundo player que aparece na tela **Ao vivo**) só toca quando essa tela está aberta — antes ele decodificava o mesmo vídeo e baixava um segundo stream o tempo todo, mesmo com o operador na Fila ou na Busca. Ao abrir o **Ao vivo** no meio de um show, o espelho entra alinhado ao telão.
- **Log de diagnóstico da reprodução**: cada tentativa fica registrada em `logs/palco.log`, dentro da pasta de dados do app (`C:\Users\<seu usuário>\.palco-studio\logs\palco.log` no Windows; `~/.palco-studio/logs/palco.log` no Linux) — qual perfil foi usado, se o VLC aceitou, se precisou baixar e o motivo de cada falha. Se um vídeo não tocar, esse arquivo mostra exatamente onde parou.
- **Revisão do fluxo de play/show da fila**: tratamento de erro repetido do VLC (um mesmo erro não consome mais de uma tentativa), cancelamento seguro das tentativas antigas ao trocar de vídeo ou encerrar o show, e textos de status na prévia ("Tentando tocar de outra forma...", "Tentando outro formato de vídeo...", "Baixando para tocar do arquivo... N%").

## Novidades da 1.2.0

- **Créditos**: no rodapé da barra lateral há agora o link **Créditos**, que abre um modal com a igreja (**IASD - Igreja Adventista do Sétimo Dia**), o autor (**Eudes Justino**) e o e-mail **eudesjustino@gmail.com** (clicável: copia o endereço e tenta abrir o programa de e-mail), além da versão.
- **A fila não se perde mais ao fechar o app**: a sequência montada pelo operador é salva em `queue.json` (na pasta de dados) a cada mudança — incluir, remover, reordenar, renomear, e também quando o plugin do navegador mexe na fila. Ao reabrir, os itens voltam na mesma ordem, com os títulos personalizados e o selo **BAIXADO** de quem já foi baixado. Itens que são arquivos do computador e não existem mais são descartados; vídeos do YouTube cujo download foi apagado voltam a tocar online. A gravação é agrupada (250 ms) e atômica, em segundo plano — não atrasa a interface.
- **Plugin do navegador (Chrome/Edge), como subprojeto**: com o YouTube aberto, aparece o botão **“Adicionar à fila”** ao lado de curtir/compartilhar (nos Shorts, flutuante) — um clique coloca o vídeo no fim da fila do Palco. O ícone do plugin mostra a quantidade de vídeos do YouTube na fila e abre um painel com o vídeo da aba atual e a lista do que está na fila, com botão de remover. **Arquivos do computador não aparecem no plugin** — só os vídeos do YouTube. Atalho `Alt+Shift+P` adiciona o vídeo da aba ativa. O download continua exclusivo da tela **Fila** do app.
- **Ponte local entre plugin e app**: o Palco sobe um servidor HTTP só em `127.0.0.1` (porta padrão 47810, com 10 portas de reserva; o plugin encontra sozinho). Título e canal vêm do oEmbed do YouTube (~80 ms). Só extensões de navegador e programas locais são aceitos; páginas da internet recebem 403. Em **Administração → Plugin do navegador** ficam o liga/desliga, a porta, o status, as instruções de instalação e o botão “Abrir pasta do plugin”.
- **Remover pelo plugin segue a regra da Fila**: o item sai da fila e, se estava baixado, o arquivo baixado é apagado do computador.

## Novidades da 1.1.3

- **Corrigido: depois que o vídeo terminava e a tela do show fechava, nada mais tocava** (nem pela fila, nem pela pesquisa). O app reaproveitava os mesmos players VLC (prévia, show e espelho) a sessão inteira; no Windows, ao encerrar o show no fim do vídeo o player podia ficar num estado em que não volta a exibir vídeo — e, como todos os vídeos seguintes usavam aquele mesmo player, a prévia passava a dar "Não foi possível reproduzir a prévia..." e o show não abria mais. Agora **cada reprodução usa um player novo** (o anterior é parado e liberado) na prévia, no show e no espelho; eventos atrasados do player antigo são ignorados, e se um vídeo falhar o player é descartado e a prévia tenta de novo com um player limpo. Ao fechar o show no fim da sequência, os players do show e do espelho são liberados antes de esconder a janela.
- **Tela de abertura (splash screen)**: enquanto o app carrega aparece uma janela no tema escuro com o ícone, o nome, uma barra animada e a etapa atual ("Carregando...", "Preparando a interface...", "Carregando o player de vídeo..."). Os serviços são montados fora da thread da interface e a tela do operador só aparece quando está pronta.
- **Abre mais rápido**: a Fila e a Administração só são construídas quando o operador abre essas telas, e o aquecimento da busca, a verificação do yt-dlp e a limpeza de sobras de downloads só começam depois que a janela do operador aparece. Medido no sandbox (pacote Linux, mesmo computador): janela do operador em ~2,15 s (antes ~2,72 s) e app pronto em ~1,7 s.
- **Consome menos memória**: a JVM do pacote passou a usar heap de 512 MB (antes 1 GB), coletor SerialGC, geração jovem de 64 MB e compilação só em C1 (`-Xmx512m -Xms64m -XX:+UseSerialGC -XX:MaxNewSize=64m -XX:ReservedCodeCacheSize=48m -XX:TieredStopAtLevel=1`, nos três iniciadores: `Palco Studio.exe`, `.bat` e o script do Linux). Memória residente em repouso: ~285 MB (antes ~330 MB). As miniaturas agora são decodificadas em 480×270 (antes 640×360) e ficam no máximo 160 imagens em memória (antes 400) — o teto teórico do cache caiu de ~370 MB para ~80 MB.
- **Baixar agora é só pela Fila**: o botão de baixar saiu dos resultados da busca. Para baixar um vídeo, adicione-o à **Fila** e use o botão de download do item (barra e porcentagem aparecem ali mesmo); os resultados da busca ficam com **Prévia**, **Tocar no show**, **Fila** e **copiar link**.

## Novidades da 1.1.2

- **Download com porcentagem de verdade**: o yt-dlp não imprime o prefixo que o app esperava (`download:` é só o tipo do template), então nenhuma linha de progresso era reconhecida e a barra ficava em "Preparando..." até o fim. Agora as linhas são lidas por um marcador próprio e a porcentagem aparece na busca e na fila; quando o arquivo tem vídeo e áudio separados, a segunda etapa aparece como "áudio 45%", e a etapa de junção como "Finalizando...".
- **Vídeo baixado agora tem áudio**: o pacote Windows passou a incluir o `ffmpeg.exe` (em `bin\`), que o yt-dlp usa para juntar vídeo e áudio num único MP4 (até 1080p). Se o ffmpeg não estiver disponível, o app pede ao yt-dlp um arquivo único que já contém áudio (até 720p) em vez de baixar só o vídeo.
- **Prévia carrega sempre o vídeo selecionado**: ao pedir a prévia de outro vídeo, a tela é limpa (não fica mais o quadro do vídeo anterior com o título novo) e, se a URL em cache tiver expirado, o app descarta o cache e tenta uma vez de novo antes de avisar o erro.
- **Barra de progresso responde mais rápido ao clique**: o VLC passou a usar busca rápida (`input-fast-seek`) e um buffer de rede menor (450 ms no DASH, 300 ms no progressivo, 200 ms em arquivo local), então o vídeo volta a tocar poucos instantes depois de clicar na barra — tanto na prévia quanto no "Ao vivo".
- **Botões da fila mais separados e com destaque**: os botões de ação de cada item da fila ficaram maiores (36 px), com 10 px de espaço entre eles e um respiro antes do botão de remover; ao passar o mouse, o botão acende (fundo mais claro, borda e leve aumento).
- **Atualizar o yt-dlp pelo próprio app**: em **Administração → Busca e dependências** há agora a linha "Atualizar yt-dlp", que mostra a versão em uso, consulta no GitHub a última versão publicada e, se houver uma mais nova, libera o botão **Atualizar yt-dlp** — o download é validado antes de substituir o binário (nunca rebaixa a versão). Se o YouTube mudar algo, é o yt-dlp que se adapta: a busca usa a API interna do YouTube e cai automaticamente para o yt-dlp se precisar, então manter o yt-dlp atualizado é o que garante que o app continue funcionando.
- **Nada de `.m4a` sobrando na pasta**: quando o vídeo é baixado em duas partes (vídeo + áudio), o yt-dlp junta tudo num único MP4 e o áudio separado é apagado — ao concluir o download o Palco confere a pasta e remove qualquer sobra (`*.m4a`, `*.fNNN.*`, `*.part`) do mesmo vídeo; ao remover o item da fila (ou limpar a fila) o `.m4a` também vai junto com o vídeo, e na inicialização o app limpa sobras de downloads antigos.
- **Administração → Busca e dependências organizada por tipo**: os itens agora aparecem em grupos — **Busca**, **yt-dlp (busca, resolução e download)**, **Cookies e verificação do YouTube**, **Downloads** e **Diagnóstico** —, cada um com seu título, para achar cada ajuste mais rápido.
- **Cookies do navegador padrão automaticamente**: quando o YouTube pede verificação ("confirme que você não é um robô"), o Palco descobre qual é o navegador padrão do computador (Chrome, Edge, Firefox, Brave, Opera, Vivaldi ou Chromium) e repete a busca, a resolução do vídeo ou o download usando os cookies dele (`--cookies-from-browser`), sem precisar configurar nada. Se você já configurou "Cookies do navegador" ou um `cookies.txt`, essa configuração continua tendo prioridade.

## Novidades da 1.1.1

- **Som do show corrigido**: o áudio do vídeo agora é anexado como faixa de áudio da própria mídia (DASH) e o volume/mudo configurado é aplicado de fato ao player; o espelho do "Ao vivo" não gera mais um segundo som. Resultado: o show toca com som (80% por padrão) e o computador não duplica o áudio.
- **Barra do "Ao vivo" igual à da prévia**: o trecho carregado (buffer) é calculado a partir dos bytes lidos desde o último avanço/retrocesso, então depois de pular para frente a barra continua mostrando o que já foi carregado e permite avançar de novo; voltar preserva o trecho já carregado.
- **Busca mais rápida**: a pesquisa agora consulta direto a API interna do YouTube (a mesma da página do YouTube), sem iniciar o yt-dlp a cada consulta — ~0,6–0,7 s por página no sandbox, contra 1,3–1,9 s antes; o yt-dlp continua como reserva automática se a API falhar.
- **Próxima página já pré-carregada**: assim que uma página aparece, a seguinte já é buscada em segundo plano; ao passar de ~55% da rolagem ela entra na lista na hora, sem esperar o fim da página nem spinner.
- **Prévia da fila com um clique só**: ao abrir o show, a janela do operador volta ao foco, então o primeiro clique num botão (como a prévia na fila) já é o clique que abre o modal.
- **Copiar link**: botão de link (🔗) em cada resultado da busca e em cada item da fila copia o endereço do vídeo (ou o caminho do arquivo, se for local) e mostra um aviso.
- **Progresso do download em porcentagem**: ao baixar, aparece uma barra de progresso com a porcentagem ao lado do botão (na busca e na fila); o botão vira um X para cancelar. Ao concluir, um aviso confirma e o item passa a tocar do arquivo local.
- **Download entra na fila**: baixar um vídeo pela busca já o coloca na fila automaticamente. Na tela **Fila** cada item tem botão de baixar, mostra o progresso (barra + %) e, ao remover o item (ou limpar a fila), o arquivo baixado é apagado do computador.
- **"Encerrar show" agora é um botão de verdade**: ícone de X (em vez do quadrado que parecia uma caixa de seleção).
- **Avançar automaticamente desativado por padrão**: na Administração, "Avançar automaticamente" agora vem desligado (quem já usava o app é migrado uma única vez; pode ser religado quando quiser).

## Novidades da 1.1.0

- **Busca estilo YouTube, paginada com scroll infinito**: cada página traz 20 vídeos (4 a 50 na Administração) com miniatura, título, canal, visualizações e duração; ao chegar perto do fim da lista a próxima página é carregada sozinha, sem botão. Canais e playlists são filtrados — só entram vídeos.
- **Cache semântico/embeddings removido**: o modelo ONNX, o tokenizer e o cache vetorial saíram do projeto. O pacote ficou ~130 MB menor e a busca vai direto ao YouTube (1,5–3,6 s no sandbox).
- **Vídeos abrem mais rápido**: resolução prefere um único MP4 progressivo, chamadas simultâneas ao mesmo vídeo são compartilhadas, o vídeo é pré-resolvido quando o mouse passa sobre o resultado (e os 3 primeiros da busca já saem resolvendo), a tela do show abre no instante do clique e o próximo item da fila é preparado enquanto o atual toca.
- **Tela "Ao vivo"**: mostra um espelho do que está no telão (com título, posição na fila e status) e concentra os controles: pausar/continuar, anterior, próximo, barra de progresso, volume e **Encerrar show**; abaixo, "A seguir na fila". Sem nada no ar, a tela mostra apenas a mensagem de que nada está sendo reproduzido.
- **Prévia em modal flutuante**: clicar em **Prévia** (na busca ou na fila) abre o vídeo num modal sobre a tela do operador, com play/pause, parar, volume, barra de progresso arrastável e **Tocar no Show**. Fechar o modal (X, Esc ou clique fora) para a prévia. A tela do show não é afetada.
- **Adicionar vídeo à fila por link ou por arquivo do computador**: cole um link do YouTube e a miniatura/dados vêm sozinhos, ou escolha um arquivo de vídeo (mp4, mkv, mov, webm...) para tocar direto do disco. Em ambos os casos dá para definir um **título personalizado** (ex.: "Louvor especial: Adriana, Provia e Verde"), mantendo o nome original visível abaixo.
- **Barra de progresso com trecho carregado**: o trilho claro mostra o que já foi baixado pelo player e o arrasto vai só até onde o vídeo foi carregado (tanto na prévia quanto no Ao vivo).
- **Pasta de downloads configurável e organizada por dia**: na Administração é possível escolher a pasta (ou abrir no explorador); os vídeos baixados vão para uma subpasta com a data (`2026-12-25`), então downloads do mesmo dia ficam juntos.
- **Interface voltada à sonoplastia**: menu enxuto (Buscar, Fila, Ao vivo, Administração), textos em linguagem de operação e fila com número, miniaturas, etiquetas (TOCANDO AGORA, BAIXADO, ARQUIVO DO COMPUTADOR) e título personalizado.

## Funcionalidades

**Tela do operador** (abre maximizada ao iniciar):

- **Buscar**: campo com sugestões (louvor, hino, adoração, instrumental, playback, corinho), resultados em linhas estilo YouTube e rolagem infinita (a próxima página já vem pré-carregada). Em cada linha: **Prévia** (modal no operador), **Tocar no show**, **+ Fila** e **copiar link**. O download é feito na tela **Fila**.
- **Fila**: adicionar por link ou arquivo do computador, reordenar, remover (apaga o arquivo baixado, se houver), limpar, editar o título de cada item, prévia (um clique), tocar no show, copiar link, **baixar com progresso em %** (único lugar do app com o download) e tocar a sequência.
- **Ao vivo**: espelho do telão + controles (pausar/continuar, anterior, próximo, barra arrastável, volume, encerrar show) e "A seguir na fila".
- **Administração**: monitores do operador e do show, maximizar operador, show sempre no topo, avanço automático (desligado por padrão), fechar ao terminar a fila, ocultar cursor, qualidade máxima (720p–2160p), volume do show, resultados por página, plugin do navegador (ligar/desligar, porta, status, instruções), yt-dlp, cookies (navegador ou arquivo), pasta de downloads, status de dependências e salvar/restaurar.
- **Créditos**: link no rodapé da barra lateral (logo abaixo dos menus) abre o modal com IASD - Igreja Adventista do Sétimo Dia, autor Eudes Justino, e-mail eudesjustino@gmail.com e a versão do app.

**Fila entre execuções**: a fila é salva em `queue.json` a cada alteração e restaurada na abertura seguinte (ordem, títulos personalizados e selo BAIXADO). A seleção do show (item "TOCANDO AGORA") não é restaurada — o operador escolhe de onde começar.

**Plugin do navegador**: veja a seção [Plugin do navegador (Fila do YouTube)](#plugin-do-navegador-fila-do-youtube).

**Tela do show**: janela separada, sempre em tela cheia, sem botões, barras ou cursor. Só abre quando um vídeo é tocado e só é controlada pela tela do operador.

**Reprodução**: online por padrão; se o vídeo já foi baixado, o arquivo local tem prioridade automática; arquivos do computador tocam direto do disco. O player usa VLC via vlcj.

## Plugin do navegador (Fila do YouTube)

Subprojeto em `plugin/` (Manifest V3, sem dependências nem compilação), para **Chrome e Edge**:

1. Extraia o pacote do Palco Studio (a pasta `plugin` já vem ao lado do executável) ou descompacte `dist/plugin/PalcoStudio-Plugin-1.2.2.zip`.
2. Abra `chrome://extensions` (ou `edge://extensions`), ligue o **Modo do desenvolvedor** e clique em **Carregar sem compactação** → escolha a pasta `plugin`.
3. Com o Palco Studio aberto, abra um vídeo no YouTube: o botão **“Adicionar à fila”** aparece ao lado de curtir/compartilhar. O ícone do plugin na barra do navegador mostra a fila (só vídeos do YouTube) e permite remover itens.

O plugin conversa com o app por `http://127.0.0.1:47810/api/v1/...` (loopback; portas 47810–47819). Rotas: `GET /ping`, `GET /queue`, `POST /queue` (`{"url"}` ou `{"videoId"}`, opcional `"title"`), `DELETE /queue/{videoId}`. Em **Administração → Plugin do navegador** há o liga/desliga, a porta, o status e o botão para abrir a pasta. Detalhes, contrato da API e instruções em [`plugin/README.md`](plugin/README.md).

## Capturas

| | |
|---|---|
| ![Busca com scroll infinito](docs/screenshots/01-busca-scroll-infinito.png) Busca estilo YouTube com scroll infinito | ![Prévia em modal](docs/screenshots/02-previa-modal.png) Prévia em modal flutuante, com barra arrastável |
| ![Fila](docs/screenshots/04-fila.png) Fila com título personalizado e arquivo do computador | ![Tela do show](docs/screenshots/05-tela-do-show.png) Tela do show fullscreen, sem controles |
| ![Ao vivo](docs/screenshots/03-ao-vivo.png) Ao vivo: espelho do show e controles | ![Administração](docs/screenshots/06-administracao.png) Administração |
| ![Adicionar vídeo](docs/screenshots/07-adicionar-video.png) Adicionar por link ou arquivo do computador | |
| ![Plugin no YouTube](docs/screenshots/09-plugin-youtube.png) Plugin: botão "Na fila do Palco" no YouTube (1.2.0) | ![Plugin: painel da fila](docs/screenshots/08-plugin-popup.png) Plugin: painel com o vídeo aberto e a fila (só YouTube) |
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
├── media                      PlaybackService, PlayerSession, BufferTracker, VlcEngine,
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

O **plugin do navegador** é um subprojeto à parte (`plugin/`: manifest, service worker, content script, popup e ícones) que usa a `LocalApiServer` como porta de entrada; o app não depende dele para funcionar. O projeto segue SOLID com portas e adaptadores: `SearchProvider` (API direta do YouTube com reserva yt-dlp), `StreamResolver` (yt-dlp), `DownloadService` e `ThumbnailService`; os serviços são injetados via construtor a partir do `AppContext` (inversão de dependência), o que permite testar busca, fila, links e configurações com stubs. A UI usa JavaFX Properties/Observables como mecanismo de notificação (Observer), `PlaybackService` centraliza o estado de reprodução dos três players (prévia, show e espelho — padrão State) e `MainWindow` atua como fachada de navegação e de modais. Detalhes em [`docs/ARQUITETURA.md`](docs/ARQUITETURA.md).

## yt-dlp x NewPipeExtractor

O pacote inclui ainda o **ffmpeg** (`bin\ffmpeg.exe` no Windows), usado pelo yt-dlp para juntar vídeo e áudio nos downloads. O **yt-dlp** é o provedor de resolução de stream e download: é um único executável, mantido ativamente, e já entrega a resolução de formatos e o download com o mesmo binário. Na **busca**, a v1.1.1 passou a consultar primeiro a API interna do YouTube (InnerTube, a mesma do site) por HTTP, que responde em ~0,6 s por página e devolve o token de continuação da página seguinte; o yt-dlp (`ytsearch{end}:` com `--playlist-start`) continua como reserva automática. O NewPipeExtractor é uma biblioteca Java que extrai os dados diretamente das páginas do YouTube; exigiria mais código de integração, um cliente HTTP e acompanhamento das mudanças de página, sem ganho de velocidade relevante. Medições e critérios em [`docs/BENCHMARK_BUSCA.md`](docs/BENCHMARK_BUSCA.md); o script `scripts/benchmark_busca.sh` reproduz os números de busca.

## Desenvolvimento

Requisitos: JDK 21, Maven 3.8+, VLC 3 (para tocar vídeos) e yt-dlp no PATH (ou `PALCO_YTDLP`).

```bash
mvn test                 # 64 testes unitários (busca, buffer, download, miniaturas, fila, fila persistente, API local, links, paths, settings, stream)
mvn -DskipTests package  # gera target/palco-studio-1.2.2.jar e target/lib
(cd plugin && bash build.sh)  # gera dist/plugin/PalcoStudio-Plugin-1.2.2.zip e copia plugin/ para os pacotes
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
├── app/palco-studio-1.2.2.jar + app/lib/ (14 jars: JavaFX 21.0.13 win, vlcj, JNA,
│                                           Jackson, SLF4J)
├── plugin/                    plugin do navegador (Chrome/Edge) — carregar sem compactação
├── runtime/                   Eclipse Temurin JRE 21 (x64)
├── vlc/                       VLC 3.0.21 portátil (x64)
├── bin/yt-dlp.exe             yt-dlp
└── licencas/
```

O launcher nativo (`packaging/launcher/launcher.c`) foi compilado com mingw-w64 e embute o ícone e a versão do produto; o fonte acompanha o repositório.

Miniaturas: a imagem só é baixada quando o vídeo aparece num resultado de busca ou entra na fila e ainda não existe em cache; o cache em disco (`thumbnails\`) é limpo sozinho — sai o que ficou mais de 14 dias sem uso e, se passar de 800 imagens / 60 MB, as mais antigas são apagadas (o `ThumbnailService` roda essa limpeza ao iniciar e a cada 6 horas).

Dados do usuário no Windows: `%USERPROFILE%\.palco-studio\` (`settings.json`, `queue.json` — a fila salva —, `downloads\`, `downloads.json`, `thumbnails\`, `logs\`). Os vídeos baixados ficam em `downloads\<data do dia>\` (ou na pasta escolhida na Administração, também com a subpasta do dia).

## Limitações conhecidas

- A reprodução **online** depende do yt-dlp e do YouTube: em redes de datacenter/VPN o YouTube costuma pedir verificação anti-bot; nesse caso use cookies (Administração) ou atualize `bin\yt-dlp.exe`. Vídeos baixados e arquivos do computador tocam offline sem essa dependência.
- O sandbox de desenvolvimento é Linux ARM64 e não executa binários Windows; o pacote Windows foi validado por estrutura, classpath, versões dos jars (JavaFX `win`, nativos `win-x64`) e pelo mesmo conjunto de classes/bibliotecas executado no pacote Linux. O teste final em uma máquina Windows real é recomendado.
- O plugin foi testado no sandbox com Chromium 156 real (botão na página do YouTube, popup, remoção, app fechado e troca de porta); vale confirmar uma vez no Chrome/Edge de um Windows real.
- Não há assinatura de código no executável (o SmartScreen/Smart App Control pode exibir aviso na primeira execução; "Mais informações → Executar assim mesmo" ou desbloquear os arquivos).

## Licenças

O código do Palco Studio acompanha a entrega; as bibliotecas de terceiros mantêm suas licenças (VLC GPLv2+, OpenJFX e Temurin GPLv2 com Classpath Exception, vlcj GPLv3, yt-dlp Unlicense, Jackson/SLF4J/JNA Apache 2.0 ou LGPL 2.1). Consulte `licencas/` no pacote.
