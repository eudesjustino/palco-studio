package br.com.palco.media;

import br.com.palco.core.AppSettings;
import br.com.palco.core.Diag;
import br.com.palco.core.SettingsStore;
import br.com.palco.domain.Video;
import br.com.palco.download.DownloadStore;
import br.com.palco.media.engine.PlaybackEngine;
import br.com.palco.media.source.SourceBroker;
import br.com.palco.media.engine.PlaybackEngines;
import br.com.palco.media.engine.mpv.MpvNative;
import br.com.palco.media.engine.mpv.MpvPlayerSession;
import br.com.palco.media.resilience.ContentWatchdog;
import br.com.palco.media.resilience.StartDeadline;
import br.com.palco.media.session.MediaSession;
import br.com.palco.media.session.MediaState;
import br.com.palco.media.relay.MediaRelay;
import br.com.palco.media.relay.PrefetchCache;
import br.com.palco.media.relay.RelaySession;
import br.com.palco.media.relay.TrackRecovery;
import br.com.palco.playlist.PlaylistService;
import br.com.palco.ytdlp.YtDlp;
import javafx.animation.Interpolator;
import javafx.animation.KeyFrame;
import javafx.animation.KeyValue;
import javafx.animation.Timeline;
import javafx.application.Platform;
import javafx.beans.property.BooleanProperty;
import javafx.beans.property.DoubleProperty;
import javafx.beans.property.IntegerProperty;
import javafx.beans.property.LongProperty;
import javafx.beans.property.ObjectProperty;
import javafx.beans.property.SimpleBooleanProperty;
import javafx.beans.property.SimpleDoubleProperty;
import javafx.beans.property.SimpleIntegerProperty;
import javafx.beans.property.SimpleLongProperty;
import javafx.beans.property.SimpleObjectProperty;
import javafx.beans.property.SimpleStringProperty;
import javafx.beans.property.StringProperty;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.util.Duration;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Coordena os dois players (prévia do operador e tela do show), a fila e as
 * regras de avanço automático. Toda a API pública deve ser chamada na thread
 * JavaFX; callbacks do VLC são redirecionados com Platform.runLater.
 */
public final class PlaybackService {
    /**
     * Formas de tocar online, em ordem — a primeira que o VLC aceitar é a que
     * toca: (0) perfil padrão (DASH: vídeo e áudio em faixas separadas,
     * servidas pelo relay local); (1) perfil compatível (MP4 H.264 único). Se
     * nenhuma começar a tocar, o erro é mostrado ao operador — o app nunca
     * baixa o vídeo sozinho; download só pela Fila (e, quando o vídeo está
     * baixado, o arquivo local tem prioridade).
     *
     * <p>O VLC nunca fala com o YouTube: cada stream remoto é baixado pelo
     * próprio app num buffer local ({@link MediaRelay}) e entregue ao VLC por
     * {@code 127.0.0.1} — o vídeo começa assim que os primeiros bytes chegam,
     * a conexão se refaz sozinha se cair no meio e o seek reinicia o download
     * direto no ponto pedido.</p>
     */
    private static final int MAX_ONLINE_ATTEMPTS = 2;
    /**
     * O VLC abre o relay na hora, sem esperar os primeiros bytes: o relay segura
     * o pedido até os bytes chegarem (até 15 s), então o tempo de abertura do
     * player corre em paralelo com o tempo de rede. Só uma espera mínima, para
     * pegar de imediato um link já recusado (403) sem chegar a abrir o player.
     */
    private static final long RELAY_START_WAIT_MS = 40;
    /**
     * Espera pelos primeiros bytes do player armado (cue). O armado roda em
     * segundo plano e não atrasa nada: na internet de verdade os primeiros
     * bytes levam 100–400 ms, então 40 ms (a espera do show) fazia o cue quase
     * nunca armar fora do harness. Aqui vale esperar até 2,5 s — o player fica
     * carregado e pausado no primeiro quadro, e o clique só despausa.
     */
    private static final long CUE_READY_WAIT_MS = 2_500;
    /** Intervalo entre as verificações do vigia de início (prévia e show). */
    private static final long WATCH_POLL_MS = 400;
    /**
     * O VLC aceitou a URL mas não leu nenhum byte novo por este tempo: o stream
     * travou. É curto de propósito — o operador não pode esperar dezenas de
     * segundos por um vídeo que não vai abrir.
     */
    private static final long STALL_TIMEOUT_MS = 6_000;
    /** Limite absoluto de espera pelo primeiro quadro, mesmo com leitura lenta. */
    private static final long START_HARD_LIMIT_MS = 30_000;
    /** Tempo de vídeo já andando que conta como "começou a tocar". */
    private static final long STARTED_MS = 500;
    /**
     * Folga (ms) para o show assumir o relay que a prévia já está tocando: o
     * ponto pedido pode ficar até 1 s à frente do que a prévia tocou — o buffer
     * do relay já cobre esse trecho.
     */
    static final long ADOPT_AHEAD_TOLERANCE_MS = 1_000;
    /** Espera máxima pelas liberações de players em andamento antes de criar outro. */
    private static final long RELEASE_WAIT_MS = 1_500;
    /** Diferença tolerada entre o espelho ("Ao vivo") e o telão antes de reposicionar. */
    private static final long MIRROR_SYNC_TOLERANCE_MS = 700;
    /** Intervalo mínimo entre dois reposicionamentos do espelho. */
    private static final long MIRROR_SYNC_COOLDOWN_MS = 2_500;
    /**
     * Distância mínima do fim real da mídia para um "fim" do VLC ser aceito
     * como o término do vídeo. Antes disso é tratado como queda do stream.
     */
    private static final long EARLY_END_MARGIN_MS = 15_000;
    /**
     * No modo quadro a quadro, quanto esperar por quadros depois que o player já
     * diz estar tocando antes de concluir que o VLC não está entregando imagem
     * (e então repetir com o player tradicional).
     */
    private static final long FRAME_GRACE_MS = 2_500;
    /** Intervalo entre as medições da qualidade adaptativa (velocidade e buffer à frente). */
    private static final long QUALITY_POLL_MS = 1_000;
    /** Espera mínima entre duas quedas de qualidade do mesmo vídeo. */
    private static final long QUALITY_COOLDOWN_MS = 15_000;
    /** Quantas vezes a qualidade pode descer no mesmo vídeo (1080 → 720 → 480 → 360). */
    private static final int MAX_DOWNSHIFTS = 3;
    /**
     * Quantas vezes a qualidade pode subir no mesmo vídeo (rede sobrando). Precisa
     * caber a escada inteira (360 → 480 → 720 → 1080 = 3 subidas): com 2, um vídeo
     * que começava em 360p ficava preso em 720p mesmo com rede de sobra.
     */
    private static final int MAX_UPSHIFTS = 4;
    /** Buffer à frente (em segundos de vídeo) abaixo do qual a rede é considerada apertada. */
    private static final double QUALITY_LOW_BUFFER_S = 6.0;
    /** Buffer à frente (s) exigido para SUBIR a qualidade. */
    private static final double QUALITY_GOOD_BUFFER_S = 15.0;
    /** Folga mínima (rede ÷ necessidade) para começar um vídeo numa altura e para subir um degrau. */
    private static final double START_SAFETY_X = 1.3;
    private static final double QUALITY_UP_SAFETY_X = 1.15;
    /** Folga mínima para subir quando não há tabela de necessidade para as alturas. */
    private static final double QUALITY_GOOD_SPEED_X = 2.0;
    /** Intervalo mínimo entre dois registros de "rede validada" no log. */
    private static final long NETWORK_LOG_INTERVAL_MS = 10_000;

    private final StreamResolver resolver;
    /** Intermediário das fontes (quando o resolvedor é um {@link SourceBroker}): ordem por saúde, hedge e plano grudado. */
    private final SourceBroker broker;
    private final PlaylistService playlist;
    private final DownloadStore downloadStore;
    private final SettingsStore settingsStore;
    private final Supplier<AppSettings> settings;
    private final Path appHome;
    /** Pasta do relay local, da pré-carga e do buffer guardado dos itens da Fila. */
    private final Path relayTmp;
    /** Caminho da imagem de espera do show já aplicada (null = ainda não aplicada). */
    private String idleImagePath;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    /**
     * Pré-carga da Fila: um item de cada vez (um só worker), para a banda não
     * ser dividida entre vários downloads enquanto um vídeo toca.
     */
    private final ExecutorService queuePrefetchExecutor = Executors.newSingleThreadExecutor(
            r -> Thread.ofVirtual().name("palco-fila-prefetch").unstarted(r));

    /**
     * Preparo preditivo (o trabalho que acontece antes do clique): um único
     * worker resolve o link e guarda a janela de partida no cache local para o
     * que tem mais chance de ser clicado — o cartão sob o mouse, o próximo da
     * Fila, o que está visível na busca e, por último, o resto da Fila. Quem
     * está tocando não espera por ele: um pedido mais urgente interrompe o
     * atual no próximo bloco.
     */
    private final PrepQueue prepQueue = new PrepQueue();
    private final Object prepLock = new Object();
    private Thread prepWorker;
    private volatile boolean prepClosed;
    /** Vídeos com link resolvido e janela de partida no cache local. */
    private final java.util.Set<String> prepReady = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** Estado de cada vídeo (para o selo "Pronto"/"Preparando" no cartão e na Fila). */
    private final java.util.Map<String, PrepState> prepStates = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Map<String, ObjectProperty<PrepState>> prepStateProps =
            new java.util.concurrent.ConcurrentHashMap<>();
    /** Quando um preparo falhou (não insiste antes de {@link #PREP_RETRY_AFTER_MS}). */
    private final java.util.Map<String, Long> prepFailedAt = new java.util.concurrent.ConcurrentHashMap<>();
    private static final long PREP_RETRY_AFTER_MS = 60_000;
    /** Teto de tempo de um preparo (quem está tocando não espera por ele). */
    private static final long PREP_TIMEOUT_MS = 20_000;
    /** Linhas visíveis da Fila (a tela informa; o resto da Fila fica em segundo plano). */
    private final java.util.concurrent.atomic.AtomicReference<List<Video>> queueVisible =
            new java.util.concurrent.atomic.AtomicReference<>(List.of());

    private final AtomicLong previewGen = new AtomicLong();
    private final AtomicLong showGen = new AtomicLong();

    private final ObjectProperty<Video> previewVideo = new SimpleObjectProperty<>();
    private final BooleanProperty previewLoading = new SimpleBooleanProperty(false);
    private final BooleanProperty previewPlaying = new SimpleBooleanProperty(false);
    private final LongProperty previewTime = new SimpleLongProperty(0);
    private final LongProperty previewLength = new SimpleLongProperty(0);
    private final LongProperty previewBuffered = new SimpleLongProperty(0);
    /** Texto do overlay de carregamento da prévia ("Preparando vídeo...", "Tentando outro formato de vídeo..."). */
    private final StringProperty previewStatus = new SimpleStringProperty("Preparando vídeo...");

    private final ObjectProperty<Video> showVideo = new SimpleObjectProperty<>();
    private final BooleanProperty showActive = new SimpleBooleanProperty(false);
    private final BooleanProperty showLoading = new SimpleBooleanProperty(false);
    private final BooleanProperty showPlaying = new SimpleBooleanProperty(false);
    private final LongProperty showTime = new SimpleLongProperty(0);
    private final LongProperty showLength = new SimpleLongProperty(0);
    private final LongProperty showBuffered = new SimpleLongProperty(0);
    private final DoubleProperty showVolume = new SimpleDoubleProperty(80);
    private final BooleanProperty showMuted = new SimpleBooleanProperty(false);
    /** Volume da prévia (o último escolhido pelo operador): cada prévia já começa com ele. */
    private volatile int previewVolume = 60;
    /** Evita gravar o arquivo de configurações a cada passo do controle deslizante. */
    private final AtomicLong volumeSaveSeq = new AtomicLong();
    private final StringProperty showStatus = new SimpleStringProperty("Tela do show fechada");
    /** Qualidade do show em uso agora (altura em pixels) — mostrada na tela do operador. */
    private final IntegerProperty showQualityHeightProperty = new SimpleIntegerProperty(0);
    /** Qualidade escolhida à mão na tela do operador (0 = automática, decidida pela rede). */
    private final IntegerProperty showManualQualityProperty = new SimpleIntegerProperty(0);
    /** Telemetria do show para a tela do operador: resolução, formato, taxa da rede, buffer e qualidade. */
    private final StringProperty showTelemetry = new SimpleStringProperty("");
    /** Telemetria da prévia (modal do operador): resolução em uso, formato, taxa da rede, buffer e qualidade. */
    private final StringProperty previewTelemetry = new SimpleStringProperty("");
    /** Última medição usada na telemetria do show: repetida quando o quadro muda de resolução. */
    private volatile double lastShowSpeed;
    private volatile double lastShowNeed;
    private volatile double lastShowAhead;
    /** Última medição usada na telemetria da prévia: repetida quando o quadro muda de resolução. */
    private volatile double lastPreviewSpeed;
    private volatile double lastPreviewNeed;
    private volatile double lastPreviewAhead;
    /**
     * Fade-out do fim do vídeo: escurecimento da imagem (0 = normal, 1 = preta)
     * na prévia e no show. O som desce junto, no próprio player
     * ({@link PlaybackEngine}).
     */
    private final DoubleProperty previewFade = new SimpleDoubleProperty(0);
    private final DoubleProperty showFade = new SimpleDoubleProperty(0);
    private final AtomicBoolean fadeLoopRunning = new AtomicBoolean();
    /** Duração padrão do fade-out do botão "Encerrar show" (Administração troca; 0 fecha na hora). */
    private static final long STOP_FADE_MS = 700;
    private boolean stopFadeRunning;
    /**
     * Prazo total do início (clique → primeiro quadro), prévia e show (Fase D):
     * um só, de ponta a ponta, somando resolução, relay, abertura do player e
     * todas as tentativas da escada. Vencido, o Palco para de tentar e mostra a
     * falha — o operador não fica esperando sem saber se o vídeo vai tocar.
     */
    private static final long START_TOTAL_DEADLINE_MS = StartDeadline.DEFAULT_TOTAL_MS;
    /** Intervalo entre as amostras do vigia de conteúdo (meio da reprodução). */
    private static final long CONTENT_POLL_MS = 500;
    /** Quantas vezes o stream pode ser reaberto no mesmo vídeo depois de um congelamento. */
    private static final int MAX_FREEZE_REOPENS = 1;
    /** Quadros que a prévia já tinha recebido quando a tentativa atual começou. */
    private long previewFramesAtStart;
    /** Muda a cada tentativa da prévia (invalida o prazo de preparação anterior). */
    private long previewAttemptToken;
    private Timeline previewDeadline;

    private VlcEngine vlcEngine;
    /** Motor escolhido na abertura: libmpv (produção) ou VLC (reserva). */
    private PlaybackEngines.Kind engineKind = PlaybackEngines.Kind.VLC;
    private ImageView previewImageView;
    private ImageView showMirrorImageView;
    private PlaybackEngine previewSession;
    private PlaybackEngine showSession;
    private PlaybackEngine mirrorSession;
    /**
     * Player armado (cue): com o show parado, o vídeo mais provável (o do
     * cartão sob o mouse ou o próximo da Fila) já fica carregado e pausado no
     * primeiro quadro, num player do show que ainda não está no ar. O clique
     * vira só "despausar e mostrar a janela" — sem resolver o link nem
     * recarregar o player. Só um cue existe por vez, e só quando o show está
     * parado e nada mais está tocando.
     */
    private PlaybackEngine cueSession;
    private RelaySession cueRelay;
    private ResolvedStream cueStream;
    private Video cueVideo;
    private int cueHeight;
    private boolean cueFrameMode;
    /** Invalida um armamento em andamento (outro vídeo, show iniciado, prévia aberta). */
    private final AtomicLong cueGen = new AtomicLong();
    private volatile String cuePending;
    /** Vídeo sob o mouse (cartão da busca ou linha da Fila). */
    private volatile Video cueHoverVideo;
    private volatile String cueHoverId;
    /** Id do próximo item da Fila (o que toca em seguida). */
    private volatile String cueNextId;
    private ShowWindow showWindow;
    private volatile boolean engineAvailable;
    private String engineError = "Player ainda não inicializado.";
    private boolean showFinishedHandled;
    /** Tentativa atual de reprodução da prévia e do show (ver MAX_ONLINE_ATTEMPTS). */
    private int previewAttempt;
    private int showAttempt;
    /**
     * Passo de acesso ao link em uso (0 = padrão; 1.. = {@link #accessPlans()}):
     * avança quando o servidor de vídeo recusa o link (HTTP 403/410) — primeiro
     * renovando os cookies do navegador, depois pedindo outro cliente do YouTube.
     */
    private int previewAccess;
    private int showAccess;
    /** A última falha do show/prévia foi recusa do servidor de vídeo (para a mensagem final). */
    private boolean showRefused;
    private boolean previewRefused;
    /** Última tentativa cuja falha já foi tratada (o VLC repete eventos de erro). */
    private int showFailureAttempt = -1;
    private boolean showStreamLocal;
    private boolean showStreamFile;
    /**
     * Quando {@code true}, a tentativa atual do show não usa {@code :start-time}:
     * a mídia abre do início e é posicionada em {@link #showStartMillis} assim
     * que o vídeo realmente começa (ver {@code PlaybackEngine.play(..., startBySeek)}).
     */
    private boolean showSeekStart;
    /**
     * Ponto (ms) em que o vídeo atual do show deve começar. Normalmente 0; quando
     * o operador manda para o telão um vídeo que está vendo na prévia, o show
     * continua exatamente do ponto em que a prévia está.
     */
    private long showStartMillis;
    /** Último reposicionamento do espelho (evita reposicionar sem parar). */
    private long mirrorLastSeekAt;
    /** Stream do show em andamento (para (re)iniciar o espelho quando a tela "Ao vivo" abre). */
    private ResolvedStream showStream;
    /** O espelho só toca quando a tela "Ao vivo" do operador está aberta. */
    private boolean mirrorVisible;
    /**
     * Quadro único compartilhado (modo quadro a quadro): o show decodifica o
     * vídeo uma vez e a mesma imagem vai para a tela do show e para a aba
     * "Ao vivo". Sem segundo player e sem espelho.
     */
    private final LiveFrames liveFrames = new LiveFrames();
    /**
     * Sinks da prévia, do show no modo tradicional (reserva) e do espelho. Todos
     * usam os três buffers em rodízio do {@link LiveFrames}: é o que impede o
     * VLC de sobrescrever o quadro que o JavaFX ainda está desenhando (o vídeo
     * "quadriculado" que a superfície de buffer único do vlcj causava).
     */
    private final LiveFrames previewFrames = new LiveFrames();
    private final LiveFrames showFrames = new LiveFrames();
    private final LiveFrames mirrorFrames = new LiveFrames();
    /** A reprodução atual da prévia veio de um arquivo (baixado ou do computador). */
    private boolean previewStreamLocal;
    /** Reaberturas já feitas do arquivo local da prévia depois de um erro do VLC. */
    private int previewLocalRetries;
    /** Reaberturas já feitas do arquivo local do show depois de um erro do VLC. */
    private int showLocalRetries;
    /** Cada play() da prévia recebe um número; o primeiro erro de cada reprodução é tratado. */
    private long previewMediaToken;
    private long previewFailureToken = -1;
    /** Modo quadro a quadro ligado para o show atual (configuração + sem fallback). */
    private volatile boolean frameMode = true;
    /** O modo quadro a quadro já falhou nesta execução: usa o player tradicional. */
    private boolean frameFallback;
    /** O player do show já recebeu um play() na tentativa atual. */
    private boolean showPlayStarted;
    /** Quadros entregues pelo VLC no início da tentativa atual do show. */
    private long showFramesAtStart;
    private boolean attached;
    // ------------------------------------------------- Fase D: prazos, vigia de conteúdo e falha visível
    /** Instante em que vence o prazo total de início da prévia e do show (0 = sem prazo). */
    private long previewDeadlineAt;
    private long showDeadlineAt;
    /** O prazo total venceu: a falha é final (não entra na escada de tentativas). */
    private boolean previewDeadlineHit;
    private boolean showDeadlineHit;
    private Timeline showDeadline;
    private long showDeadlineToken;
    /** Vigia de conteúdo (meio da reprodução) da prévia e do show. */
    private Timeline previewContentWatch;
    private Timeline showContentWatch;
    private ContentWatchdog previewContentWatchdog;
    private ContentWatchdog showContentWatchdog;
    /** O player está esperando buffer (onBuffering < 100%) na prévia e no show. */
    private volatile boolean previewBuffering;
    private volatile boolean showBuffering;
    /** Reaberturas por congelamento já feitas no vídeo atual (limite MAX_FREEZE_REOPENS). */
    private int previewFreezeReopens;
    private int showFreezeReopens;
    /** O vídeo congelou no meio: a mensagem final fala do congelamento. */
    private boolean previewFroze;
    private boolean showFroze;
    /** O relay recusou abrir porque o servidor de vídeo está em descanso (disjuntor aberto). */
    private boolean previewCircuitOpen;
    private boolean showCircuitOpen;
    /** Falha visível da prévia (texto do aviso na tela da prévia; vazio = nenhuma). */
    private final StringProperty previewError = new SimpleStringProperty("");
    // ------------------------------------------------- Fase E: sessão de mídia única (máquina de estados)
    /**
     * Sessão de mídia da prévia e do show: um vídeo pedido, com a sua máquina
     * de estados (RESOLVING → OPENING → PLAYING → … → ENDED/FAILED) e o
     * histórico de transições que vai para o log estruturado. Quando o show
     * assume o stream que a prévia está tocando, a MESMA sessão passa para a
     * tela do show ({@link MediaSession#handoff}) — não há duas sessões para o
     * mesmo vídeo e o mesmo buffer.
     */
    private final ObjectProperty<MediaSession> previewMedia = new SimpleObjectProperty<>();
    private final ObjectProperty<MediaSession> showMedia = new SimpleObjectProperty<>();
    private final AtomicLong mediaSessionSeq = new AtomicLong();
    private volatile long previewTotalBytes;
    private volatile long showTotalBytes;
    /** Relay local (criado sob demanda): baixa o stream e o entrega ao VLC por 127.0.0.1. */
    private MediaRelay mediaRelay;
    /** Cache local (Fase C): fonte da verdade do que já está em disco. */
    private final br.com.palco.cache.MediaCache cache;
    /** Modo culto: a Fila inteira é fixada e guardada no cache para tocar sem internet. */
    private volatile boolean cultoMode;
    private RelaySession previewRelay;
    /** Stream resolvido que a prévia está tocando (o show assume o mesmo relay quando o vídeo vai para o telão). */
    private ResolvedStream previewStream;
    private RelaySession showRelay;
    private RelaySession mirrorRelay;
    private final BufferTracker previewBuffer = new BufferTracker();
    private final BufferTracker showBuffer = new BufferTracker();
    /** Liberações de players (stop + release do VLC) ainda em andamento. */
    private final List<Thread> pendingReleases = Collections.synchronizedList(new ArrayList<>());
    /** Vigias de início da prévia e do show (rodam na thread da interface). */
    private Timeline previewWatch;
    private Timeline showWatch;
    private long previewRequestedAt;
    private long showRequestedAt;
    private int previewLoggedAttempt = -1;
    private int showLoggedAttempt = -1;

    // ------------------------------------------------ qualidade adaptativa (Fase 2)
    /** Altura escolhida para o show/prévia (0 = a da Administração). Desce com rede ruim, sobe com rede boa. */
    private int showQualityHeight;
    private int previewQualityHeight;
    private int showDownshifts;
    private int previewDownshifts;
    private int showUpshifts;
    private int previewUpshifts;
    private long showLastDownshiftAt;
    private long previewLastDownshiftAt;
    private int showLowSpeedTicks;
    private int previewLowSpeedTicks;
    private int showGoodSpeedTicks;
    private int previewGoodSpeedTicks;
    /** Último registro de validação da rede no log (ms) — evita repetir a cada segundo. */
    private long lastNetworkLogAt;
    /** Quando o vigia de qualidade atual foi armado (ms) — evita decidir no susto do início. */
    private long qualityWatchArmedAt;
    /** Posição (ms) em que a prévia deve continuar depois de uma troca de qualidade/formato. */
    private long previewResumeMillis;
    /** Posição inicial (ms) da tentativa atual da prévia (para o vigia de início). */
    private long previewStartPos;
    /**
     * Velocidade de download medida no vídeo anterior (bytes/s). A escolha
     * inicial do próximo vídeo já leva em conta a rede que o operador tem: se
     * a última reprodução não acompanhou em 1080p, o próximo já começa mais leve.
     */
    private volatile double lastMeasuredBps;
    /** Vigia da qualidade adaptativa (mede velocidade e buffer enquanto o vídeo toca). */
    private Timeline qualityWatch;
    /** Qualidade manual do show (0 = automática); vale para o vídeo atual e os próximos até voltar para automática. */
    private volatile int showManualQuality;
    /** Muda a cada troca de qualidade pedida: cancela a preparação anterior. */
    private volatile long qualityPrepGen;
    /** Tempo máximo esperando o buffer da nova qualidade ficar pronto antes de trocar (ms). */
    private static final long SWITCH_WARM_TIMEOUT_MS = 3_000;
    /** Quantos segundos de vídeo da nova qualidade o buffer deve ter à frente da posição atual. */
    private static final double SWITCH_WARM_SPAN_S = 3.0;
    /** Folga (ms) à frente da posição atual ao aquecer o buffer da nova qualidade. */
    private static final long SWITCH_WARM_LEAD_MS = 500;
    /** Controle da preparação de qualidade em andamento (evita pedir a mesma troca de novo a cada segundo). */
    private final Object qualityPrepLock = new Object();
    private boolean qualityPrepInFlight;
    private int qualityPrepHeight;
    private long qualityPrepToken;
    private long qualityPrepTokenGen = -1;

    private Consumer<String> onError = message -> System.err.println("[Palco] " + message);
    private Consumer<String> onInfo = message -> System.out.println("[Palco] " + message);

    public PlaybackService(StreamResolver resolver, PlaylistService playlist,
                           DownloadStore downloadStore,
                           SettingsStore settingsStore, Supplier<AppSettings> settings, Path appHome) {
        this(resolver, playlist, downloadStore, settingsStore, settings, appHome, appHome.resolve("tmp"));
    }

    /**
     * @param relayTmp pasta do cache de reprodução (relay, pré-carga e buffer da
     *                 Fila); na instalação fica em {@code <dados do usuário>/tmp}
     */
    public PlaybackService(StreamResolver resolver, PlaylistService playlist,
                           DownloadStore downloadStore,
                           SettingsStore settingsStore, Supplier<AppSettings> settings, Path appHome,
                           Path relayTmp) {
        this.resolver = resolver;
        this.broker = resolver instanceof SourceBroker b ? b : null;
        this.playlist = playlist;
        this.downloadStore = downloadStore;
        this.settingsStore = settingsStore;
        this.settings = settings;
        this.appHome = appHome;
        this.relayTmp = relayTmp;
        AppSettings s = settings.get();
        // O cache local fica ao lado da pasta de trabalho (<dados do usuário>/cache),
        // não dentro de tmp/: ele sobrevive ao fechamento do app.
        Path cacheDir = cacheDirFor(relayTmp);
        this.cache = new br.com.palco.cache.MediaCache(cacheDir, s.cacheMaxMb * br.com.palco.cache.MediaCache.MB);
        this.cultoMode = s.cultoMode;
        this.showVolume.set(s.showVolume);
        this.showMuted.set(s.showMuted);
        this.previewVolume = s.previewVolume;
        FadeOut.setDefaultMillis(s.fadeOutMs);
        watchQueueForPrefetch();
    }

    /** Pasta do cache local: {@code <dados do usuário>/cache} quando a de trabalho é {@code .../tmp}. */
    static Path cacheDirFor(Path relayTmp) {
        Path name = relayTmp.getFileName();
        if (name != null && "tmp".equals(name.toString()) && relayTmp.getParent() != null) {
            return relayTmp.getParent().resolve("cache");
        }
        return relayTmp.resolve("cache");
    }

    /** Cache local de mídia (manifesto, pré-carga, pinos) — usado pela Administração. */
    public br.com.palco.cache.MediaCache cache() {
        return cache;
    }

    public boolean cultoMode() {
        return cultoMode;
    }

    /**
     * Modo culto (Administração → Cache local): fixa todos os vídeos da Fila e
     * pré-carrega cada um por inteiro, em ordem, para que a fila toque sem
     * internet. Desligar solta os pinos (menos os fixados um a um na Fila).
     */
    public void setCultoMode(boolean on) {
        if (cultoMode == on) {
            return;
        }
        cultoMode = on;
        for (Video video : new ArrayList<>(playlist.items())) {
            if (video == null || video.id == null || video.id.isBlank() || video.isLocalFile()) {
                continue;
            }
            boolean keep = on || video.pinned;
            cache.pin(video.id, keep);
            if (on && downloadStore.find(video.id).isEmpty()) {
                fullPrefetchQueued(video);
            }
        }
        Diag.log("play", "Modo culto " + (on ? "ligado: Fila inteira será guardada no cache local" : "desligado"));
    }

    /**
     * Fixa (ou solta) um item da Fila: fixado não sai do cache por falta de
     * espaço e é pré-carregado por inteiro. O pino fica no próprio item
     * ({@code Video.pinned}), persistido com a Fila.
     */
    public boolean togglePin(int index) {
        if (index < 0 || index >= playlist.items().size()) {
            return false;
        }
        Video video = playlist.items().get(index);
        if (video == null || video.id == null || video.id.isBlank()) {
            return false;
        }
        boolean pinned = !video.pinned;
        playlist.setPinned(index, pinned);
        boolean keep = pinned || cultoMode;
        cache.pin(video.id, keep);
        if (keep) {
            if (!video.isLocalFile() && downloadStore.find(video.id).isEmpty()) {
                fullPrefetchQueued(video);
            }
            Diag.log("play", "Fila: " + video.id + " fixado no cache local");
        } else {
            Diag.log("play", "Fila: " + video.id + " solto (volta a poder sair por espaço)");
        }
        return pinned;
    }

    /**
     * Todo vídeo que entra na Fila (à mão, pelo plugin ou restaurado ao abrir o
     * app) entra também no preparo preditivo: o link é resolvido e a janela de
     * partida fica no cache local antes do clique. O próximo item da Fila vai
     * na frente; o resto é preparado em segundo plano, um por vez, para não
     * disputar a banda com o vídeo que toca. Quando o operador abre a prévia
     * ou toca no show, o relay adota esses bytes e o vídeo abre quase na hora.
     */
    private void watchQueueForPrefetch() {
        playlist.items().addListener((javafx.collections.ListChangeListener<Video>) change -> {
            boolean changed = false;
            while (change.next()) {
                if (change.wasAdded()) {
                    changed = true;
                }
                if (change.wasRemoved()) {
                    changed = true;
                    for (Video video : change.getRemoved()) {
                        // Um item substituído por ele mesmo (renomear, fixar) continua na Fila.
                        if (video == null || video.id == null || !playlist.contains(video.id)) {
                            forgetQueuedBuffer(video);
                            if (video != null) {
                                forgetPrep(video.id);
                            }
                        }
                    }
                }
            }
            if (changed) {
                refreshQueuePrep();
            }
        });
        // A Fila restaurada na abertura já estava na lista quando este serviço nasceu.
        refreshQueuePrep();
    }

    /**
     * O vídeo saiu da Fila: o buffer guardado dele (o cache de reprodução, não
     * o download) e a pré-carga são apagados.
     */
    private void forgetQueuedBuffer(Video video) {
        if (video == null || video.id == null || video.id.isBlank()) {
            return;
        }
        MediaRelay relay = mediaRelay;
        if (relay == null) {
            return;
        }
        try {
            relay.buffers().removeVideo(video.id);
            relay.prefetch().removeVideo(video.id);
            // O pino é do item da Fila: saiu da Fila, sai o pino também.
            cache.pin(video.id, false);
            cache.removeVideo(video.id);
        } catch (RuntimeException ignored) {
        }
    }

    /**
     * A detecção do runtime de JavaScript pode terminar depois do primeiro item
     * da Fila: o worker de preparo espera um pouco para o yt-dlp já sair com ele.
     */
    private void awaitJsRuntimeForPrep() {
        long deadline = System.currentTimeMillis() + 8_000;
        while (!resolver.jsRuntimeReady() && System.currentTimeMillis() < deadline && !prepClosed) {
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    // --------------------------------------------- preparo preditivo (antes do clique)

    /** Estado de preparo de um vídeo: o que o selo do cartão e da Fila mostram. */
    public enum PrepState {
        /** Ainda não preparado: o clique resolve o link e baixa do zero. */
        NONE,
        /** Preparando agora (link + janela de partida). */
        PREPARING,
        /** Pronto: link resolvido e janela de partida no cache local — abre em menos de 1 s. */
        READY
    }

    /**
     * Tamanho-alvo da janela de partida: ~2 MB de vídeo+áudio, o que o player
     * precisa para começar e continuar baixando enquanto toca. O resto do
     * vídeo não é baixado aqui (isso é o download da Fila).
     */
    public static final long START_WINDOW_BYTES = 2_000_000L;
    static final int START_WINDOW_MIN_SECONDS = 2;

    /**
     * Quantos segundos de vídeo valem a janela de partida numa altura: os
     * ~2 MB de {@link #START_WINDOW_BYTES} divididos pelo que a altura consome
     * por segundo ({@link #needBpsFor}), limitado por {@code capSeconds} (o
     * ajuste de pré-carga da Administração). Assim a janela é sempre do mesmo
     * tamanho em bytes: 1080p ~4 s, 720p ~7 s, 480p e 360p 10 s.
     */
    public static int startWindowSeconds(int height, int capSeconds) {
        double need = needBpsFor(height);
        int cap = Math.max(START_WINDOW_MIN_SECONDS, capSeconds);
        long s = Math.round(START_WINDOW_BYTES / need);
        return (int) Math.max(START_WINDOW_MIN_SECONDS, Math.min(cap, s));
    }

    /**
     * A tela de busca informa o que está visível (na ordem da tela) e o que
     * vem logo abaixo da dobra. O que saiu da tela sai da fila de preparo; o
     * que entrou vai para a frente dela.
     */
    public void setSearchPrep(List<Video> visible, List<Video> ahead) {
        List<PrepQueue.Demand> list = new ArrayList<>();
        list.addAll(prepDemands("busca", ahead, PrepQueue.PRIORITY_AHEAD));
        list.addAll(prepDemands("busca", visible, PrepQueue.PRIORITY_VISIBLE));
        prepQueue.replace("busca", list);
        kickPrep();
    }

    /** O mouse entrou num cartão ou linha da Fila (null = saiu): ele vai para a frente do preparo. */
    public void hoverPrep(Video video) {
        prepQueue.replace("mouse", video == null ? List.of()
                : prepDemands("mouse", List.of(video), PrepQueue.PRIORITY_MOUSE));
        cueHoverVideo = video;
        cueHoverId = video == null ? null : video.id;
        kickPrep();
        if (video != null) {
            stopCueLeaveDelay();
            armCueIfReady(video);
        } else {
            // Ao sair do cartão, o "próximo da Fila" só é armado se o mouse não
            // voltar a um cartão em 350 ms: evita ficar armando/desarmando à
            // toa quando a lista se redesenha sob o ponteiro.
            scheduleCueForCandidate();
        }
    }

    private javafx.animation.PauseTransition cueLeaveDelay;

    /** Agenda o armado do candidato (próximo da Fila) para daqui a 350 ms. */
    private void scheduleCueForCandidate() {
        if (!Platform.isFxApplicationThread()) {
            armCueForCandidate();
            return;
        }
        if (cueLeaveDelay == null) {
            cueLeaveDelay = new javafx.animation.PauseTransition(javafx.util.Duration.millis(350));
            cueLeaveDelay.setOnFinished(event -> armCueForCandidate());
        }
        cueLeaveDelay.playFromStart();
    }

    private void stopCueLeaveDelay() {
        if (cueLeaveDelay != null) {
            cueLeaveDelay.stop();
        }
    }

    /**
     * Arma o player para o vídeo mais provável agora (o cartão sob o mouse ou,
     * sem mouse, o próximo da Fila), se ele já estiver pronto. Chamado quando o
     * candidato muda (mouse sai do cartão, show encerra, fila muda).
     */
    private void armCueForCandidate() {
        Video hovered = cueHoverVideo;
        if (hovered != null) {
            armCueIfReady(hovered);
            return;
        }
        String id = cueNextId;
        if (id == null) {
            if (cueVideo != null && cueEligible(cueVideo)) {
                disarmCue("outro vídeo em foco");
            }
            return;
        }
        for (Video v : playlist.items()) {
            if (id.equals(v.id)) {
                // Só mexe no player armado se o show está parado: durante um
                // pedido de show (ou com vídeo no ar) o cue em uso não é tocado.
                if (cueEligible(v)) {
                    armCueIfReady(v);
                }
                return;
            }
        }
    }

    /** A tela da Fila informa as linhas visíveis; o resto da Fila fica em segundo plano. */
    public void setQueueVisible(List<Video> visible) {
        queueVisible.set(visible == null ? List.of() : List.copyOf(visible));
        refreshQueuePrep();
    }

    /**
     * Recalcula o preparo da Fila: o próximo item (o que toca em seguida) na
     * frente, as linhas visíveis depois e o resto em segundo plano. Chamado
     * quando a Fila muda (item adicionado, removido, reordenado), quando o
     * vídeo atual muda e quando a tela da Fila é aberta.
     */
    public void refreshQueuePrep() {
        List<Video> items = new ArrayList<>(playlist.items());
        int current = playlist.currentIndex();
        List<Video> rest = new ArrayList<>();
        for (int i = 0; i < items.size(); i++) {
            if (i != current && i != current + 1) {
                rest.add(items.get(i));
            }
        }
        List<PrepQueue.Demand> list = new ArrayList<>();
        list.addAll(prepDemands("fila", rest, PrepQueue.PRIORITY_BACKGROUND));
        list.addAll(prepDemands("fila", queueVisible.get(), PrepQueue.PRIORITY_VISIBLE));
        Video next = current + 1 < items.size() ? items.get(current + 1) : null;
        if (next != null) {
            list.addAll(prepDemands("fila", List.of(next), PrepQueue.PRIORITY_NEXT));
        }
        cueNextId = next == null ? null : next.id;
        prepQueue.replace("fila", list);
        kickPrep();
        // O armado do próximo passa pelo mesmo atraso do hover: a Fila muda
        // muito (inclusive ao pedir o show) e não pode desarmar o player em uso.
        scheduleCueForCandidate();
    }

    /** O próximo item da Fila depois do atual (null quando o atual é o último). */
    private Video nextQueueVideo() {
        List<Video> items = playlist.items();
        int next = playlist.currentIndex() + 1;
        return next >= 0 && next < items.size() ? items.get(next) : null;
    }

    /** Estado de preparo do vídeo (para o selo do cartão e da Fila). */
    public PrepState prepState(String videoId) {
        if (videoId == null) {
            return PrepState.NONE;
        }
        PrepState state = prepStates.get(videoId);
        return state == null ? PrepState.NONE : state;
    }

    /** Propriedade observável do estado de preparo (o selo escuta esta). */
    public javafx.beans.value.ObservableValue<PrepState> prepStateProperty(String videoId) {
        String key = videoId == null ? "" : videoId;
        return prepStateProps.computeIfAbsent(key, k -> new SimpleObjectProperty<>(prepState(k)));
    }

    /** Esquece o preparo de um vídeo (saiu da Fila, link recusado, busca nova). */
    public void forgetPrep(String videoId) {
        if (videoId == null) {
            return;
        }
        prepReady.remove(videoId);
        prepFailedAt.remove(videoId);
        prepQueue.remove(videoId);
        setPrepState(videoId, PrepState.NONE);
    }

    /**
     * O clique num vídeo que ainda não está pronto: ele passa na frente de
     * tudo no preparo (o clique em si segue o caminho normal e resolve o link
     * na hora; o resolvedor compartilha o mesmo pedido em andamento).
     */
    public void prioritizePrep(Video video) {
        if (video == null || video.id == null || video.id.isBlank()) {
            return;
        }
        prepFailedAt.remove(video.id);
        if (prepReady.contains(video.id)) {
            return;
        }
        prepQueue.replace("clique", prepDemands("clique", List.of(video), PrepQueue.PRIORITY_MOUSE));
        kickPrep();
    }

    /** Pedidos de uma origem, sem os que não precisam de rede ou já estão prontos. */
    private List<PrepQueue.Demand> prepDemands(String origin, List<Video> videos, int priority) {
        List<PrepQueue.Demand> list = new ArrayList<>();
        if (videos == null) {
            return list;
        }
        long now = System.currentTimeMillis();
        for (Video video : videos) {
            if (video == null || video.id == null || video.id.isBlank() || video.isLocalFile()) {
                continue;
            }
            if (prepReady.contains(video.id) || downloadStore.find(video.id).isPresent()) {
                continue; // já está pronto ou já está no disco: abre do arquivo
            }
            Long failed = prepFailedAt.get(video.id);
            if (failed != null && now - failed < PREP_RETRY_AFTER_MS) {
                continue; // falhou há pouco: não insiste
            }
            list.add(new PrepQueue.Demand(origin, video, priority));
        }
        return list;
    }

    private void kickPrep() {
        if (prepClosed) {
            return;
        }
        synchronized (prepLock) {
            if (prepWorker == null || !prepWorker.isAlive()) {
                prepWorker = Thread.ofVirtual().name("palco-preparo").start(this::runPrepLoop);
            }
            prepLock.notifyAll();
        }
    }

    /** Um vídeo por vez, sempre o mais urgente; quem está tocando não espera por ele. */
    private void runPrepLoop() {
        while (!prepClosed) {
            PrepQueue.Item item = prepQueue.peek();
            if (item == null) {
                synchronized (prepLock) {
                    try {
                        prepLock.wait(1000);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
                continue;
            }
            if (prepReady.contains(item.videoId())) {
                prepQueue.done(item);
                continue;
            }
            boolean keep = prepareItem(item);
            if (!keep) {
                prepQueue.done(item);
            } else {
                // Interrompido (saiu da tela, algo mais urgente, vídeo abrindo): espera um
                // pouco antes de tentar de novo, para não girar em falso.
                synchronized (prepLock) {
                    try {
                        prepLock.wait(200);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            }
        }
    }

    /**
     * O preparo não começa (e para no próximo bloco) enquanto um vídeo está
     * abrindo no show ou na prévia, ou logo depois de o show cair de qualidade
     * (rede apertada): quem está tocando não espera por ele.
     */
    private boolean prepBlocked() {
        if (prepClosed) {
            return true;
        }
        if (showActive.get() && showLoading.get()) {
            return true;
        }
        if (previewSession != null && previewLoading.get()) {
            return true;
        }
        if (showActive.get() && showPlaying.get() && showLastDownshiftAt > 0
                && System.currentTimeMillis() - showLastDownshiftAt < 15_000) {
            return true;
        }
        if (previewSession != null && previewPlaying.get() && previewLastDownshiftAt > 0
                && System.currentTimeMillis() - previewLastDownshiftAt < 15_000) {
            return true;
        }
        return false;
    }

    /**
     * Resolve o link e guarda a janela de partida no cache local. Devolve
     * {@code true} quando foi interrompido (saiu da tela, apareceu algo mais
     * urgente) e o item deve continuar na fila para ser retomado depois.
     */
    private boolean prepareItem(PrepQueue.Item item) {
        Video video = item.video();
        if (!prepQueue.contains(video.id)) {
            return false;
        }
        if (prepBlocked()) {
            return true; // tenta de novo daqui a pouco
        }
        setPrepState(video.id, PrepState.PREPARING);
        long startedAt = System.nanoTime();
        BooleanSupplier cancelled = () -> prepClosed || prepBlocked() || prepQueue.preempted(item);
        int height = initialQualityHeight();
        try {
            // A detecção do runtime de JavaScript pode terminar depois do primeiro item.
            awaitJsRuntimeForPrep();
            if (cancelled.getAsBoolean()) {
                restorePrepState(video.id);
                return true;
            }
            ResolvedStream stream = resolveFor(video, height, false, cancelled, 0);
            if (stream == null || stream.local() || stream.cacheKey() == null) {
                if (cancelled.getAsBoolean()) {
                    restorePrepState(video.id);
                    return true;
                }
                prepFailedAt.put(video.id, System.currentTimeMillis());
                restorePrepState(video.id);
                return false;
            }
            if (cancelled.getAsBoolean()) {
                restorePrepState(video.id);
                return true;
            }
            AppSettings s = settings.get();
            boolean full = cultoMode || video.pinned || cache.pinned(video.id);
            int seconds = startWindowSeconds(height, s.cachePrefetchSeconds);
            br.com.palco.cache.MediaCache.PrefetchResult r = cache.prefetch(stream.cacheKey(), video.title, stream,
                    video.durationSeconds, seconds, false, br.com.palco.cache.MediaCache.PRIORITY_NORMAL,
                    PREP_TIMEOUT_MS, cancelled);
            if (r.cancelled() || cancelled.getAsBoolean()) {
                restorePrepState(video.id);
                return true;
            }
            if (r.bytes() <= 0) {
                prepFailedAt.put(video.id, System.currentTimeMillis());
                restorePrepState(video.id);
                return false;
            }
            prepReady.add(video.id);
            setPrepState(video.id, PrepState.READY);
            long ms = (System.nanoTime() - startedAt) / 1_000_000;
            Diag.log("play", "Preparo: " + video.id + " pronto em " + ms + " ms (janela de " + seconds + " s, "
                    + (r.bytes() / 1024) + " KB no cache local, " + profileLabel(stream, null) + ")");
            if (full) {
                // Fixado ou modo culto: depois da janela, completa o vídeo em segundo plano.
                submitFullPrefetch(video, stream);
            }
            maybeArmCue(video, stream, height);
            return false;
        } catch (RuntimeException e) {
            if (cancelled.getAsBoolean()) {
                restorePrepState(video.id);
                return true;
            }
            prepFailedAt.put(video.id, System.currentTimeMillis());
            restorePrepState(video.id);
            Diag.log("play", "Preparo: " + video.id + " não iniciou (" + messageOf(e) + ")");
            return false;
        }
    }

    /** Preparo interrompido: volta para "sem preparo" (os bytes já baixados ficam no cache). */
    private void restorePrepState(String videoId) {
        if (!prepReady.contains(videoId)) {
            setPrepState(videoId, PrepState.NONE);
        }
    }

    private void setPrepState(String videoId, PrepState state) {
        if (videoId == null || videoId.isBlank()) {
            return;
        }
        if (state == PrepState.NONE) {
            prepStates.remove(videoId);
        } else {
            prepStates.put(videoId, state);
        }
        ObjectProperty<PrepState> prop = prepStateProps.get(videoId);
        if (prop == null) {
            return;
        }
        if (Platform.isFxApplicationThread()) {
            prop.set(state);
        } else {
            Platform.runLater(() -> prop.set(state));
        }
    }

    /** Fixado ou modo culto: baixa o vídeo inteiro em segundo plano (fora do worker de preparo). */
    private void submitFullPrefetch(Video video, ResolvedStream stream) {
        try {
            queuePrefetchExecutor.submit(() -> runFullPrefetch(video, stream));
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
            // app fechando
        }
    }

    private void runFullPrefetch(Video video, ResolvedStream stream) {
        try {
            AppSettings s = settings.get();
            br.com.palco.cache.MediaCache.PrefetchResult r = cache.prefetch(stream.cacheKey(), video.title,
                    stream, video.durationSeconds, Math.max(1, s.cachePrefetchSeconds), true,
                    br.com.palco.cache.MediaCache.PRIORITY_NORMAL, 0, () -> !playlist.contains(video.id));
            Diag.log("play", "Fila: pré-carga completa de " + video.id
                    + (r.complete() ? " concluída" : r.cancelled() ? " cancelada" : " parcial")
                    + " (" + (r.bytes() / (1024 * 1024)) + " MB no cache local)");
        } catch (RuntimeException e) {
            Diag.log("play", "Fila: pré-carga completa de " + video.id + " falhou (" + messageOf(e) + ")");
        }
    }

    /**
     * Item fixado ou modo culto: garante o download completo em segundo plano.
     * Se o item ainda não foi preparado, o próprio worker de preparo completa
     * o vídeo depois da janela de partida; se já está pronto, começa aqui.
     */
    private void fullPrefetchQueued(Video video) {
        if (video == null || video.id == null || video.id.isBlank() || video.isLocalFile()
                || downloadStore.find(video.id).isPresent()) {
            return;
        }
        if (!prepReady.contains(video.id)) {
            refreshQueuePrep();
            return;
        }
        try {
            queuePrefetchExecutor.submit(() -> {
                try {
                    ResolvedStream stream = resolveFor(video, initialQualityHeight(), false, () -> false, 0);
                    if (stream != null && !stream.local() && stream.cacheKey() != null) {
                        runFullPrefetch(video, stream);
                    }
                } catch (RuntimeException e) {
                    Diag.log("play", "Fila: pré-carga completa de " + video.id + " não iniciou (" + messageOf(e) + ")");
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
            // app fechando
        }
    }

    // ------------------------------------------------------ player armado (cue)

    /** Um cue pronto para virar o show: a sessão já carregada, o relay e o stream. */
    private record CuedShow(PlaybackEngine session, RelaySession relay, ResolvedStream stream, int height) {
    }

    /** O vídeo mais provável agora: o do cartão/linha sob o mouse ou, sem mouse, o próximo da Fila. */
    private String cueCandidate() {
        String hovered = cueHoverId;
        return hovered != null ? hovered : cueNextId;
    }

    /**
     * O cue só vale quando o show está parado, nada mais está tocando e o
     * vídeo é o mais provável (cartão sob o mouse ou próximo da Fila). Fora
     * disso, o clique segue o caminho normal (que já está preparado).
     */
    private boolean cueEligible(Video video) {
        if (video == null || video.id == null || video.id.isBlank() || video.isLocalFile()) {
            return false;
        }
        return cueIdle() && video.id.equals(cueCandidate());
    }

    /** Dá para (re)armar o player agora: motor libmpv, modo quadro a quadro, show parado e prévia calada. */
    private boolean cueIdle() {
        if (engineKind != PlaybackEngines.Kind.MPV) {
            return false; // o VLC (reserva) não sabe armar; o clique segue o caminho normal
        }
        if (!frameMode) {
            return false; // modo tradicional (player + espelho) segue o caminho normal
        }
        // "Show parado": nenhum vídeo no ar. O app mantém uma sessão do show
        // ociosa desde o arranque (showSession != null sem showVideo), então a
        // condição é showActive/showVideo, não a existência da sessão.
        if (showActive.get() || showVideo.get() != null) {
            return false;
        }
        // previewPlaying (e não previewSession.isPlaying()): a sessão da prévia
        // continua "tocando" para o motor depois do stop até ser liberada.
        return !previewPlaying.get();
    }

    /**
     * Chamado pelo worker de preparo quando um vídeo fica pronto: se ele é o
     * mais provável e o show está parado, carrega-o pausado no player do show
     * (em segundo plano; o clique não espera por isto).
     */
    private void maybeArmCue(Video video, ResolvedStream stream, int height) {
        if (stream == null || stream.local() || stream.cacheKey() == null || !cueEligible(video)) {
            return;
        }
        if (cueVideo != null && !video.id.equals(cueVideo.id)) {
            disarmCue("outro vídeo em foco");
        }
        if (video.id.equals(cuePending) || (cueVideo != null && video.id.equals(cueVideo.id))) {
            return;
        }
        long gen = cueGen.incrementAndGet();
        cuePending = video.id;
        try {
            executor.submit(() -> armCueWithRelay(video, stream, height, gen));
        } catch (java.util.concurrent.RejectedExecutionException e) {
            cuePending = null;
        }
    }

    /**
     * O vídeo mais provável já está pronto (link + janela no cache local): só
     * falta carregá-lo pausado no player do show. Resolve pelo cache do
     * resolvedor (sem rede) e arma em segundo plano.
     */
    private void armCueIfReady(Video video) {
        if (video == null || video.id == null || video.id.isBlank() || !prepReady.contains(video.id)) {
            return;
        }
        if (!cueIdle()) {
            return;
        }
        if (cueVideo != null && !video.id.equals(cueVideo.id)) {
            // O mouse passou para outro vídeo: o player armado do anterior sai
            // antes (ele ocupa a sessão e o relay que o novo vai usar).
            disarmCue("outro vídeo em foco");
        }
        if (!cueEligible(video)) {
            return;
        }
        if (video.id.equals(cuePending) || (cueVideo != null && video.id.equals(cueVideo.id))) {
            return;
        }
        long gen = cueGen.incrementAndGet();
        cuePending = video.id;
        try {
            executor.submit(() -> {
                try {
                    if (gen != cueGen.get() || !cueEligible(video)) {
                        return;
                    }
                    int height = initialQualityHeight();
                    ResolvedStream stream = resolveFor(video, height, false, () -> cueGen.get() != gen, 0);
                    if (stream == null || stream.local() || stream.cacheKey() == null) {
                        return;
                    }
                    armCueWithRelay(video, stream, height, gen);
                } catch (RuntimeException e) {
                    Diag.log("play", "Preparo: player armado de " + video.id + " não iniciou (" + messageOf(e) + ")");
                } finally {
                    if (video.id.equals(cuePending)) {
                        cuePending = null;
                    }
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            cuePending = null;
        }
    }

    /** Abre o relay do cue (sem recovery) e arma o player na thread da interface. */
    private void armCueWithRelay(Video video, ResolvedStream stream, int height, long gen) {
        RelaySession relay = null;
        try {
            if (gen != cueGen.get() || !cueEligible(video)) {
                return;
            }
            long openedAt = System.nanoTime();
            // Sem recovery: se o link cair antes do clique, o cue é descartado
            // e o clique resolve de novo pelo caminho normal.
            relay = relay().open(stream, null);
            boolean ready = relay.awaitReady(CUE_READY_WAIT_MS);
            if (!ready || relay.error() != null) {
                relay.closeAsync();
                return;
            }
            if (gen != cueGen.get() || !cueEligible(video)) {
                relay.closeAsync();
                return;
            }
            RelaySession finalRelay = relay;
            long ms = (System.nanoTime() - openedAt) / 1_000_000;
            Platform.runLater(() -> armCueOnFx(video, stream, height, gen, finalRelay, ms));
        } catch (RuntimeException e) {
            if (relay != null) {
                relay.closeAsync();
            }
            Diag.log("play", "Preparo: player armado de " + video.id + " não abriu (" + messageOf(e) + ")");
        } finally {
            if (video.id.equals(cuePending)) {
                cuePending = null;
            }
        }
    }

    private void armCueOnFx(Video video, ResolvedStream stream, int height, long gen, RelaySession relay, long ms) {
        if (gen != cueGen.get() || !cueEligible(video)) {
            relay.closeAsync();
            return;
        }
        boolean mode = settings.get() == null || settings.get().showMirrorFrameExact;
        frameMode = mode;
        PlaybackEngine session = null;
        try {
            session = newShowSession(); // listeners inertes enquanto showSession == null
            if (!session.cue(PlaybackSource.online(relay.videoUrl(), relay.audioUrl(), relay.totalBytes()), 0)) {
                dispose(session);
                relay.closeAsync();
                return;
            }
        } catch (RuntimeException e) {
            dispose(session);
            relay.closeAsync();
            Diag.log("play", "Preparo: player armado de " + video.id + " falhou (" + messageOf(e) + ")");
            return;
        }
        cueSession = session;
        cueRelay = relay;
        cueStream = stream;
        cueVideo = video;
        cueHeight = height;
        cueFrameMode = mode;
        Diag.log("play", "Preparo: player armado com " + video.id + " (primeiros bytes em " + ms + " ms, "
                + profileLabel(stream, relay) + ") — o clique só despausa");
    }

    /** Descarta o player armado (sem tocar). */
    private void disarmCue(String why) {
        cueGen.incrementAndGet();
        cuePending = null;
        PlaybackEngine session = cueSession;
        RelaySession relay = cueRelay;
        Video video = cueVideo;
        cueSession = null;
        cueRelay = null;
        cueStream = null;
        cueVideo = null;
        cueHeight = 0;
        if (session != null) {
            dispose(session);
        }
        closeRelay(relay);
        if (video != null) {
            Diag.log("play", "Preparo: player armado com " + video.id + " descartado (" + why + ")");
        }
    }

    /**
     * O clique: o cue vira o show quando é exatamente o vídeo pedido, do
     * início, na mesma altura e no mesmo modo de quadro. Qualquer diferença
     * descarta o cue e o show segue o caminho normal.
     */
    private CuedShow takeCueForShow(Video video, long wanted) {
        PlaybackEngine session = cueSession;
        Video cued = cueVideo;
        RelaySession relay = cueRelay;
        if (session == null || cued == null || video == null || relay == null
                || !cueMatches(cued.id, video.id, wanted, cueHeight, showQualityHeight, cueFrameMode, frameMode,
                relay.error() == null)) {
            return null;
        }
        CuedShow show = new CuedShow(session, relay, cueStream, cueHeight);
        cueSession = null;
        cueRelay = null;
        cueStream = null;
        cueVideo = null;
        cueHeight = 0;
        cueGen.incrementAndGet();
        return show;
    }

    /**
     * O player armado serve para este pedido? Só quando é o mesmo vídeo, do
     * início, na mesma altura e no mesmo modo de quadro, com o relay são.
     * Função pura, para teste.
     */
    static boolean cueMatches(String cuedId, String wantedId, long wantedMillis, int cuedHeight, int wantedHeight,
                              boolean cuedFrameMode, boolean frameMode, boolean relayHealthy) {
        return cuedId != null && cuedId.equals(wantedId) && wantedMillis == 0
                && cuedHeight == wantedHeight && cuedFrameMode == frameMode && relayHealthy;
    }

    /** O cue virou o show: a sessão já carregada passa a ser a do show (só falta despausar). */
    private void promoteCue(Video video, CuedShow cued) {
        showSession = cued.session();
        showRelay = cued.relay();
        showStream = cued.stream();
        showStreamLocal = false;
        showStreamFile = false;
        showQualityHeight = cued.height();
        showQualityHeightProperty.set(showQualityHeight);
        openShowMediaSession(video);
        Diag.log("play", "Show " + video.id + ": player armado — vídeo já carregado, só despausa ("
                + cued.relay().describe() + ")");
    }

    /**
     * Início do show a partir do player armado: a mídia já está carregada e
     * pausada no primeiro quadro; aqui só sobe o volume, despausa e ligam-se
     * os vigias — o mesmo pós-início de {@link #beginShowPlayback}.
     */
    private void beginCuedShowPlayback(long gen) {
        if (gen != showGen.get()) {
            return;
        }
        PlaybackEngine session = showSession;
        if (session == null) {
            handleShowFailure("O player do show não está disponível.");
            return;
        }
        AppSettings s = settings.get();
        long total = showRelay != null ? showRelay.totalBytes()
                : (showStream != null ? showStream.totalBytes() : 0);
        showTotalBytes = total;
        showBuffer.start(total);
        showBuffered.set(0);
        updateShowTelemetry(0, 0, 0);
        try {
            boolean sameMonitor = s.operatorScreen == s.showScreen;
            showWindow.showOn(s.showScreen, s.showAlwaysOnTop, s.showHideCursor, sameMonitor, false);
            int volume = (int) Math.round(showVolume.get());
            showFade.set(0);
            showBuffering = false;
            if (frameMode) {
                liveFrames.clear();
                showFramesAtStart = liveFrames.frameCount();
                showPlayStarted = true;
            }
            session.setVolume(volume);
            session.setMute(showMuted.get());
            if (!session.resume()) {
                handleShowFailure("Não foi possível retomar o vídeo armado na tela do show.");
                return;
            }
            Diag.log("play", "Show " + (showVideo.get() == null ? "?" : showVideo.get().id)
                    + ": player armado despausado (volume " + volume + "%" + (showMuted.get() ? ", mudo" : "")
                    + ", " + (System.nanoTime() - showRequestedAt) / 1_000_000 + " ms após o clique)");
            mediaTo(showMedia.get(), MediaState.OPENING, "player armado — vídeo já carregado");
            showCircuitOpen = false;
            armShowWatchdog(gen, showAttempt, session);
            armQualityWatch(gen, showAttempt, session);
            armShowContentWatch(gen, showAttempt, session);
            prefetchNextItem(playlist.currentIndex());
        } catch (RuntimeException e) {
            failShow("Falha ao retomar o vídeo na tela do show: " + e.getMessage());
        }
    }

    /** ESC na tela do show: encerra o show como o botão "Encerrar show". */
    private void onShowEscape() {
        if (showActive.get()) {
            showStop();
        } else {
            // Tela de falha aberta no telão: o ESC fecha, como o "Encerrar show".
            dismissShowFailure();
        }
    }

    /** O telão está mostrando o aviso de falha (Fase D)? */
    public boolean showFailureShowing() {
        ShowWindow w = showWindow;
        return w != null && w.isShowing() && w.failureShowing() && !showActive.get();
    }

    /**
     * Fecha o aviso de falha do telão (ESC na tela do show ou na do operador,
     * ou "Encerrar show"). Não mexe no show em andamento.
     */
    public void dismissShowFailure() {
        if (!showActive.get() && showWindow != null && showWindow.isShowing()) {
            MediaSession failed = showMedia.get();
            if (failed != null && failed.state() == MediaState.FAILED) {
                failed.to(MediaState.ENDED, "aviso de falha fechado");
            }
            showWindow.hide();
            showStatus.set("Tela do show fechada");
            Diag.log("play", "Tela do show fechada (aviso de falha)");
        }
    }

    public void setOnError(Consumer<String> onError) {
        this.onError = onError == null ? message -> { } : onError;
    }

    public void setOnInfo(Consumer<String> onInfo) {
        this.onInfo = onInfo == null ? message -> { } : onInfo;
    }

    /**
     * Cria os players VLC sobre as superfícies JavaFX. Deve ser chamado uma vez,
     * na thread JavaFX, depois que as ImageViews existirem.
     */
    public boolean attach(ImageView previewImageView, ImageView showMirrorImageView, ShowWindow window) {
        if (attached) {
            return engineAvailable;
        }
        attached = true;
        this.showWindow = window;
        // Guardadas para as fábricas de player: cada reprodução cria um player
        // novo sobre a mesma superfície JavaFX.
        this.previewImageView = previewImageView;
        this.showMirrorImageView = showMirrorImageView;
        // Fade-out do fim do vídeo: o telão escurece junto com o som.
        if (showWindow != null) {
            showWindow.fadeOpacityProperty().bind(showFade);
            // ESC na tela do show faz o mesmo que o botão "Encerrar show".
            showWindow.setOnEscape(this::onShowEscape);
            // Imagem de espera (Administração → Tela do show) já na abertura do app.
            applyShowIdleImage(settings.get());
        }
        // Modo quadro a quadro: a mesma imagem (o mesmo quadro) vai para a tela
        // do show e para a aba "Ao vivo". O listener roda na thread da interface.
        liveFrames.imageProperty().addListener((obs, oldImage, newImage) -> {
            if (!frameMode || showVideo.get() == null || !showActive.get()) {
                return;
            }
            if (showWindow != null && showWindow.imageView() != null) {
                showWindow.imageView().setImage(newImage);
            }
            if (this.showMirrorImageView != null) {
                this.showMirrorImageView.setImage(newImage);
            }
            refreshShowTelemetryForFrame(oldImage, newImage);
        });
        // Prévia e espelho também usam os três buffers (nunca a superfície de
        // buffer único do vlcj, que deixava o vídeo quadriculado).
        previewFrames.imageProperty().addListener((obs, oldImage, newImage) -> {
            // Depois de "Parar" ou de um erro o player é liberado em segundo
            // plano e ainda pode entregar um ou dois quadros: eles são
            // ignorados para o quadro antigo não voltar atrás do aviso.
            if (this.previewImageView != null && previewVideo.get() != null) {
                this.previewImageView.setImage(newImage);
                refreshPreviewTelemetryForFrame(oldImage, newImage);
            }
        });
        showFrames.imageProperty().addListener((obs, oldImage, newImage) -> {
            if (!frameMode && showWindow != null && showWindow.imageView() != null
                    && showVideo.get() != null && showActive.get()) {
                showWindow.imageView().setImage(newImage);
            }
            refreshShowTelemetryForFrame(oldImage, newImage);
        });
        mirrorFrames.imageProperty().addListener((obs, oldImage, newImage) -> {
            if (this.showMirrorImageView != null && showVideo.get() != null && showActive.get()) {
                this.showMirrorImageView.setImage(newImage);
            }
        });
        frameMode = settings.get() == null || settings.get().showMirrorFrameExact;
        try {
            // Motor de vídeo: libmpv é o motor de produção; o VLC fica como
            // reserva (se a libmpv não estiver instalada ou o operador pedir VLC
            // na Administração). A escolha vale até fechar o aplicativo.
            MpvNative.setAppHome(appHome);
            String preference = settings.get() == null ? PlaybackEngines.AUTO : settings.get().videoEngine;
            boolean mpvOk = MpvNative.available();
            PlaybackEngines.Kind kind = PlaybackEngines.choose(preference, mpvOk, true);
            if (kind == PlaybackEngines.Kind.VLC) {
                vlcEngine = new VlcEngine(appHome);
                if (!vlcEngine.available()) {
                    if (mpvOk) {
                        // VLC pedido/esperado mas ausente: usa a libmpv.
                        kind = PlaybackEngines.Kind.MPV;
                    } else {
                        engineKind = PlaybackEngines.Kind.VLC;
                        engineAvailable = false;
                        engineError = "Nenhum motor de vídeo disponível. " + MpvNative.error()
                                + " Alternativa: " + vlcEngine.error();
                        showStatus.set("Player indisponível");
                        return false;
                    }
                }
            }
            engineKind = kind;
            previewSession = newPreviewSession();
            showSession = newShowSession();
            // No modo quadro a quadro não existe espelho (não há segundo player).
            mirrorSession = frameMode ? null : newMirrorSession();
            engineAvailable = true;
            engineError = "";
            Diag.log("play", "Motor de vídeo: " + engineDescription()
                    + " (preferência: " + PlaybackEngines.normalize(preference) + ")");
            return true;
        } catch (Throwable t) {
            engineAvailable = false;
            engineError = "Não foi possível inicializar o player: "
                    + (t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage());
            showStatus.set("Player indisponível");
            return false;
        }
    }

    /** Motor escolhido na abertura do aplicativo. */
    public PlaybackEngines.Kind engineKind() {
        return engineKind;
    }

    /** Nome curto do motor em uso para os logs: "libmpv" ou "VLC". */
    private String engineLabel() {
        return engineKind == PlaybackEngines.Kind.MPV ? "libmpv" : "VLC";
    }

    /** Descrição do motor em uso (ex.: "libmpv (mpv 0.37.0)" ou "VLC 3.0.20 Vetinari"). */
    public String engineDescription() {
        PlaybackEngine session = previewSession != null ? previewSession : showSession;
        if (session != null) {
            return session.engineVersion();
        }
        if (engineKind == PlaybackEngines.Kind.MPV) {
            return "libmpv" + (MpvNative.version().isEmpty() ? "" : " (" + MpvNative.version() + ")");
        }
        return "VLC " + VlcEngine.version();
    }

    /**
     * Cria uma sessão de reprodução no motor escolhido: libmpv (produção) ou
     * VLC (reserva). Todas entregam os quadros ao mesmo {@link LiveFrames}.
     */
    private PlaybackEngine newPlayer(LiveFrames frames, String name, boolean silent, PlaybackEngine.Listener listener) {
        if (engineKind == PlaybackEngines.Kind.MPV) {
            return new MpvPlayerSession(MpvNative.library(), frames, name, silent, listener);
        }
        return new PlayerSession(vlcEngine, frames, name, silent, listener);
    }

    /**
     * Fábricas de player. Cada reprodução usa um player recém-criado e o anterior é
     * descartado (stop + release): no Windows o VLC pode ficar num estado em que não
     * volta a exibir vídeo depois de um término de sequência ou de um erro — a
     * superfície de vídeo (Direct3D) não é reanexada —, então recriar o player a cada
     * reprodução é o jeito confiável de garantir que o próximo vídeo sempre toque, na
     * prévia e no show, seja da fila, da busca ou baixado.
     */
    /**
     * Envolve um listener para que eventos de um player já substituído/liberado sejam
     * ignorados (um evento atrasado do player antigo não pode mexer na prévia ou no
     * show do player novo).
     */
    private static PlaybackEngine.Listener guarded(java.util.function.BooleanSupplier current,
                                                  PlaybackEngine.Listener delegate) {
        return new PlaybackEngine.Listener() {
            @Override
            public void onPlaying() {
                if (current.getAsBoolean()) {
                    delegate.onPlaying();
                }
            }

            @Override
            public void onPaused() {
                if (current.getAsBoolean()) {
                    delegate.onPaused();
                }
            }

            @Override
            public void onStopped() {
                if (current.getAsBoolean()) {
                    delegate.onStopped();
                }
            }

            @Override
            public void onFinished() {
                if (current.getAsBoolean()) {
                    delegate.onFinished();
                }
            }

            @Override
            public void onTime(long millis) {
                if (current.getAsBoolean()) {
                    delegate.onTime(millis);
                }
            }

            @Override
            public void onLength(long millis) {
                if (current.getAsBoolean()) {
                    delegate.onLength(millis);
                }
            }

            @Override
            public void onError() {
                if (current.getAsBoolean()) {
                    delegate.onError();
                }
            }

            @Override
            public void onBuffering(float percent) {
                if (current.getAsBoolean()) {
                    delegate.onBuffering(percent);
                }
            }
        };
    }

    private PlaybackEngine newPreviewSession() {
        PlaybackEngine[] self = new PlaybackEngine[1];
        PlaybackEngine session = newPlayer(previewFrames, "preview", false,
                guarded(() -> self[0] == previewSession, new PlaybackEngine.Listener() {
                @Override
                public void onPlaying() {
                    Platform.runLater(() -> {
                        previewPlaying.set(true);
                        previewLoading.set(false);
                        logPreviewStarted();
                        mediaTo(previewMedia.get(), MediaState.PLAYING, "começou a tocar");
                    });
                }

                @Override
                public void onPaused() {
                    Platform.runLater(() -> {
                        previewPlaying.set(false);
                        mediaTo(previewMedia.get(), MediaState.PAUSED, "pausada pelo operador");
                    });
                }

                @Override
                public void onStopped() {
                    Platform.runLater(() -> previewPlaying.set(false));
                }

                @Override
                public void onFinished() {
                    Platform.runLater(() -> {
                        previewPlaying.set(false);
                        // O stream terminou sem a prévia ter começado a tocar
                        // (link recusado, mídia vazia): conta como falha para a
                        // escada de tentativas continuar em vez de ficar no aviso.
                        if (previewLoading.get()) {
                            handlePreviewFailure();
                        } else {
                            mediaEnd(previewMedia.get(), "fim do vídeo");
                        }
                    });
                }

                @Override
                public void onTime(long millis) {
                    long read = previewBytesRead();
                    Platform.runLater(() -> {
                        previewTime.set(millis);
                        previewBuffered.set(previewBuffer.update(millis, previewLength.get(), read));
                    });
                    armFadeIfNeeded(previewLength.get(), millis);
                }

                @Override
                public void onLength(long millis) {
                    Platform.runLater(() -> previewLength.set(millis));
                }

                @Override
                public void onError() {
                    Platform.runLater(PlaybackService.this::handlePreviewFailure);
                }

                @Override
                public void onBuffering(float percent) {
                    previewBuffering = percent < 100f;
                }
            }));
        self[0] = session;
        return session;
    }

    private PlaybackEngine newShowSession() {
        PlaybackEngine[] self = new PlaybackEngine[1];
        PlaybackEngine.Listener listener = guarded(() -> self[0] == showSession, new PlaybackEngine.Listener() {
                @Override
                public void onPlaying() {
                    Platform.runLater(() -> {
                        if (!showActive.get()) {
                            return;
                        }
                        showPlaying.set(true);
                        showLoading.set(false);
                        showStatus.set(showStreamLocal
                                ? (showStreamFile ? "Reproduzindo do arquivo do computador" : "Reproduzindo do arquivo baixado")
                                : "Reproduzindo online");
                        logShowStarted();
                        mediaTo(showMedia.get(), MediaState.PLAYING, "começou a tocar");
                    });
                }

                @Override
                public void onPaused() {
                    Platform.runLater(() -> {
                        showPlaying.set(false);
                        if (showActive.get()) {
                            showStatus.set("Pausado");
                            mediaTo(showMedia.get(), MediaState.PAUSED, "pausado pelo operador");
                        }
                    });
                }

                @Override
                public void onStopped() {
                    Platform.runLater(() -> {
                        if (!showLoading.get()) {
                            showPlaying.set(false);
                        }
                    });
                }

                @Override
                public void onFinished() {
                    Platform.runLater(PlaybackService.this::handleShowFinished);
                }

                @Override
                public void onTime(long millis) {
                    long read = showBytesRead();
                    Platform.runLater(() -> {
                        showTime.set(millis);
                        showBuffered.set(showBuffer.update(millis, showLength.get(), read));
                    });
                    armFadeIfNeeded(showLength.get(), millis);
                }

                @Override
                public void onLength(long millis) {
                    Platform.runLater(() -> showLength.set(millis));
                }

                @Override
                public void onError() {
                    Platform.runLater(() -> handleShowFailure("O player reportou erro ao reproduzir o vídeo."));
                }

                @Override
                public void onBuffering(float percent) {
                    showBuffering = percent < 100f;
                    if (percent < 100f) {
                        Platform.runLater(() -> {
                            if (showActive.get() && !showPlaying.get()) {
                                showStatus.set("Carregando...");
                            }
                        });
                    }
                }
            });
        // Modo quadro a quadro: o player entrega os quadros ao LiveFrames (decodificação
        // única). Modo tradicional (reserva): o VLC desenha direto na ImageView do show.
        PlaybackEngine session = newPlayer(frameMode ? liveFrames : showFrames, "show", false, listener);
        self[0] = session;
        session.setMute(showMuted.get());
        return session;
    }

    private PlaybackEngine newMirrorSession() {
        PlaybackEngine session = newPlayer(mirrorFrames, "mirror", true, new PlaybackEngine.Listener() {
                @Override
                public void onPlaying() {
                    Diag.log("play", "Espelho: começou a tocar");
                }

                @Override
                public void onTime(long millis) {
                    Platform.runLater(() -> syncMirror(millis));
                }

                @Override
                public void onError() {
                    Diag.log("play", "Espelho: o player reportou erro");
                }

                @Override
                public void onFinished() {
                    Diag.log("play", "Espelho: fim da mídia");
                }
            });
        session.setMute(true);
        session.setVolume(0);
        return session;
    }

    /**
     * Fade-out da imagem no fim do vídeo: o quadro escurece até preto junto
     * com o som (o volume desce no {@link PlaybackEngine}). O aviso de tempo do
     * VLC chega a cada ~250 ms, grosso demais para um escurecimento suave; por
     * isso, ao entrar no trecho final, um laço próprio lê a posição a cada
     * 50 ms e publica o escurecimento para as telas (telão, Ao vivo, prévia e
     * espelho).
     */
    private void armFadeIfNeeded(long length, long millis) {
        long span = FadeOut.span(length, FadeOut.defaultMillis());
        if (span > 0 && millis >= length - span - 250 && millis < length
                && fadeLoopRunning.compareAndSet(false, true)) {
            Thread.ofVirtual().name("palco-fade-out").start(this::runFadeLoop);
        }
    }

    private void runFadeLoop() {
        try {
            PlaybackEngine pPrev = null;
            PlaybackEngine sPrev = null;
            double pPrevFade = 0.0;
            double sPrevFade = 0.0;
            boolean logged = false;
            while (true) {
                PlaybackEngine ps = previewSession;
                PlaybackEngine ss = showSession;
                long pl = previewLength.get();
                long sl = showLength.get();
                boolean pIn = inFadeWindow(ps, pl);
                boolean sIn = inFadeWindow(ss, sl);
                double pf = fadeAt(ps, pl);
                double sf = fadeAt(ss, sl);
                // Fim da mídia: o VLC zera a posição e o quadro final (que já
                // escureceu) ficaria claro de novo. Mantém o preto até o
                // próximo play/stop, que zera o fade.
                if (ps != null && ps == pPrev && pPrevFade > 0.3 && pf < pPrevFade
                        && !ps.isPlaying() && !ps.isPaused() && !ps.isStopRequested()) {
                    pf = 1.0;
                }
                if (ss != null && ss == sPrev && sPrevFade > 0.3 && sf < sPrevFade
                        && !ss.isPlaying() && !ss.isPaused() && !ss.isStopRequested()) {
                    sf = 1.0;
                }
                pPrev = ps;
                sPrev = ss;
                pPrevFade = pf;
                sPrevFade = sf;
                if (!logged) {
                    logged = true;
                    Diag.log("play", "Fade da imagem: iniciado (prévia=" + pIn + ", show=" + sIn + ")");
                }
                final double pFade = pf;
                final double sFade = sf;
                Platform.runLater(() -> {
                    if (ps == previewSession) {
                        previewFade.set(pFade);
                    }
                    if (ss == showSession && !stopFadeRunning) {
                        showFade.set(sFade);
                    }
                });
                if (!pIn && !sIn) {
                    Diag.log("play", "Fade da imagem: concluído (prévia=" + Math.round(pf * 100)
                            + "%, show=" + Math.round(sf * 100) + "%)");
                    break;
                }
                Thread.sleep(50);
            }
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        } finally {
            fadeLoopRunning.set(false);
        }
    }

    /** O player está no trecho final do vídeo (onde a imagem escurece)? */
    private static boolean inFadeWindow(PlaybackEngine session, long length) {
        if (session == null || length <= 0 || FadeOut.defaultMillis() <= 0) {
            return false;
        }
        long span = FadeOut.span(length, FadeOut.defaultMillis());
        long t = session.time();
        if (t >= length - 40) {
            return false;
        }
        if (t < length - span - 100) {
            return false;
        }
        // Parado (fim da mídia ou player liberado) no trecho final: não fica lendo para sempre.
        return session.isPlaying() || session.isPaused();
    }

    /**
     * Escurecimento da imagem (0..1) para a posição atual do player. Quando a
     * mídia termina dentro do trecho final, o quadro final fica preto (1.0).
     */
    private static double fadeAt(PlaybackEngine session, long length) {
        if (session == null || length <= 0 || FadeOut.defaultMillis() <= 0) {
            return 0.0;
        }
        return FadeOut.dim(session.time(), length, FadeOut.defaultMillis());
    }

    /**
     * Descarta o player da prévia (se houver). O player novo só é criado na
     * hora de tocar, depois que a liberação terminar (ver {@link #awaitReleases}).
     */
    private void resetPreviewSession() {
        stopPreviewContentWatch();
        dispose(previewSession);
        previewSession = null;
        closeRelay(previewRelay);
        previewRelay = null;
        previewStream = null;
    }

    /** Descarta os players do show e do espelho; o próximo show cria players novos. */
    private void resetShowSessions() {
        releaseShowSessions();
    }

    /** Para e libera os players do show e do espelho (o próximo show recria). */
    private void releaseShowSessions() {
        stopShowContentWatch();
        dispose(showSession);
        showSession = null;
        dispose(mirrorSession);
        mirrorSession = null;
        closeRelay(showRelay);
        showRelay = null;
        closeRelay(mirrorRelay);
        mirrorRelay = null;
    }

    /**
     * Relay local (criado na primeira reprodução online). Fica no app inteiro:
     * um servidor em 127.0.0.1, porta efêmera, que serve ao VLC o que o app
     * baixa do YouTube.
     */
    private synchronized MediaRelay relay() {
        if (mediaRelay == null) {
            try {
                // O relay guarda o buffer (cache de reprodução) dos vídeos que
                // continuam na Fila: tocar o mesmo vídeo de novo não baixa tudo.
                mediaRelay = new MediaRelay(relayTmp, id -> playlist.contains(id), cache);
                Diag.log("play", "Relay local iniciado em 127.0.0.1:" + mediaRelay.port());
            } catch (IOException e) {
                throw new IllegalStateException("Não foi possível abrir o buffer local de vídeo: " + e.getMessage(), e);
            }
        }
        return mediaRelay;
    }

    /** Fecha uma sessão do relay em segundo plano (não bloqueia a interface). */
    private static void closeRelay(RelaySession relay) {
        if (relay != null) {
            relay.closeAsync();
        }
    }

    /** Bytes já baixados para a prévia (posição no buffer do relay, ou leitura do VLC no arquivo local). */
    private long previewBytesRead() {
        RelaySession relay = previewRelay;
        if (relay != null) {
            return relay.downloadedBytes();
        }
        PlaybackEngine session = previewSession;
        return session == null ? -1 : session.readBytes();
    }

    /** Bytes já baixados para o show (posição no buffer do relay, ou leitura do VLC no arquivo local). */
    private long showBytesRead() {
        RelaySession relay = showRelay;
        if (relay != null) {
            return relay.downloadedBytes();
        }
        PlaybackEngine session = showSession;
        return session == null ? -1 : session.readBytes();
    }

    /**
     * Descarta um player. O stop/release do VLC esperam a thread de entrada
     * encerrar e podem demorar vários segundos num stream de rede travado — por
     * isso a liberação roda em segundo plano. Fazer isso na thread da interface
     * era o que congelava o app ao trocar de vídeo, ao repetir uma tentativa e
     * ao fechar a prévia ou o show.
     */
    private void dispose(PlaybackEngine session) {
        if (session == null) {
            return;
        }
        Thread thread = session.releaseAsync();
        if (thread != null) {
            pendingReleases.add(thread);
        }
    }

    /**
     * Espera (sempre fora da thread da interface) as liberações de players em
     * andamento. O VLC não pode liberar um player e iniciar outro ao mesmo
     * tempo: o player novo chega a receber o evento de "tocando", mas fica
     * parado no 0:00 e, no Windows, sem áudio. Por isso um player novo só é
     * criado depois que os anteriores terminarem de ser liberados.
     */
    private void awaitReleases() {
        List<Thread> copy;
        synchronized (pendingReleases) {
            if (pendingReleases.isEmpty()) {
                return;
            }
            copy = new ArrayList<>(pendingReleases);
        }
        long deadline = System.nanoTime() + RELEASE_WAIT_MS * 1_000_000L;
        for (Thread thread : copy) {
            long leftMs = (deadline - System.nanoTime()) / 1_000_000L;
            if (leftMs <= 0) {
                break;
            }
            try {
                thread.join(leftMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        synchronized (pendingReleases) {
            pendingReleases.removeIf(thread -> !thread.isAlive());
            if (!pendingReleases.isEmpty()) {
                Diag.log("play", "Liberação do player anterior ainda em andamento após " + RELEASE_WAIT_MS
                        + " ms; o player novo vai tocar mesmo assim");
            }
        }
    }

    /** Há um motor de vídeo pronto (libmpv ou VLC)? */
    public boolean engineAvailable() {
        return engineAvailable;
    }

    /** Motivo de o player não estar disponível (vazio quando está). */
    public String engineError() {
        return engineError;
    }

    // ------------------------------------------------------------------ prévia

    public void playPreview(Video video) {
        if (video == null) {
            return;
        }
        if (!ensureEngine()) {
            return;
        }
        // Mesmo vídeo já preparando ou tocando: não recria o player nem repete a
        // resolução (o clique repetido não pode reiniciar o que já está no ponto).
        Video current = previewVideo.get();
        if (current != null && current.id != null && current.id.equals(video.id)) {
            if (previewLoading.get() || previewPlaying.get()) {
                return;
            }
            if (previewSession != null) {
                previewSession.togglePause();
                return;
            }
        }
        long gen = previewGen.incrementAndGet();
        stopPreviewWatch();
        stopPreviewContentWatch();
        previewRequestedAt = System.nanoTime();
        prioritizePrep(video);
        previewDeadlineAt = StartDeadline.at(System.currentTimeMillis(), START_TOTAL_DEADLINE_MS).deadlineAt();
        previewDeadlineHit = false;
        previewFreezeReopens = 0;
        previewFroze = false;
        previewCircuitOpen = false;
        previewBuffering = false;
        previewError.set("");
        previewLoggedAttempt = -1;
        previewVideo.set(video);
        previewLoading.set(true);
        previewPlaying.set(false);
        previewTime.set(0);
        previewLength.set(0);
        previewBuffered.set(0);
        previewFade.set(0);
        previewTotalBytes = 0;
        previewAttempt = 0;
        previewAccess = 0;
        previewRefused = false;
        previewLocalRetries = 0;
        previewStreamLocal = false;
        previewQualityHeight = initialQualityHeight();
        previewResumeMillis = 0;
        previewStartPos = 0;
        previewDownshifts = 0;
        previewUpshifts = 0;
        previewLastDownshiftAt = 0; // vídeo novo: a troca do vídeo anterior não conta nesta espera
        previewLowSpeedTicks = 0;
        previewGoodSpeedTicks = 0;
        previewFrames.clear();
        if (previewImageView != null) {
            previewImageView.setImage(null);
        }
        // O texto do modal diz em que fase o início está: a maior parte da
        // espera é a resolução do link pelo yt-dlp, antes dos primeiros bytes.
        previewStatus.set("Buscando o link do vídeo...");
        Diag.log("play", "Prévia: " + video.id + " — " + video.displayTitle());
        Diag.log("play", "Prévia " + video.id + ": qualidade inicial " + previewQualityHeight
                + "p (máximo da Administração " + settings.get().maxHeight + "p; " + networkSummary() + ")");
        mediaEnd(previewMedia.get(), "outro vídeo pedido na prévia");
        previewMedia.set(openMediaSession("prévia", video));
        resetPreviewSession();
        // A prévia vai baixar e tocar: o player armado do show (se havia) sai de cena.
        disarmCue("prévia aberta");
        resolveAndPlayPreview(video, gen, 0);
    }

    /**
     * Resolve o vídeo em segundo plano e manda a prévia tocar, com uma escada de
     * tentativas quando o stream não fica pronto:
     * <ol>
     *   <li>perfil padrão (DASH: vídeo e áudio em faixas separadas, baixadas pelo
     *       app e servidas ao VLC pelo relay local);</li>
     *   <li>formato compatível (MP4 H.264 progressivo).</li>
     * </ol>
     * O relay só precisa dos primeiros bytes para o VLC começar: o restante do
     * vídeo continua sendo baixado enquanto toca.
     * O app não baixa o vídeo sozinho: esgotadas as tentativas, mostra o erro
     * (o download é só pela Fila).
     * O player só é criado depois que o anterior terminar de ser liberado. Se a
     * resolução falhar, a prévia é limpa e o erro é mostrado (a tela nunca fica
     * com o quadro do vídeo anterior).
     */
    private void resolveAndPlayPreview(Video video, long gen, int attempt) {
        armPreviewDeadline(gen, attempt);
        boolean compatible = attempt >= 1;
        int quality = previewQualityHeight > 0 ? previewQualityHeight : settings.get().maxHeight;
        // Se outro vídeo for pedido antes deste terminar, o yt-dlp é encerrado e
        // este pedido é descartado (vale sempre o pedido mais novo).
        java.util.function.BooleanSupplier cancelled = () -> gen != previewGen.get();
        previewStartPos = Math.max(0, previewResumeMillis);
        executor.submit(() -> {
            ResolvedStream stream;
            try {
                stream = resolveFor(video, quality, compatible, cancelled, previewAccess);
                previewAccess = Math.max(previewAccess, wonIndex(video));
            } catch (Exception e) {
                Platform.runLater(() -> {
                    if (gen != previewGen.get()) {
                        Diag.log("play", "Prévia " + video.id + ": pedido anterior descartado (outro vídeo foi pedido)");
                        return;
                    }
                    String msg = messageOf(e);
                    Diag.log("play", "Prévia " + video.id + ": falha ao resolver (tentativa " + attempt + "): " + msg);
                    if (isLinkRefused(msg) && canRetryOnline(video) && previewAccess + 1 < accessStepCount()) {
                        previewRefused = true;
                        retryPreviewWithNextAccess(video, msg);
                        return;
                    }
                    if (isLinkRefused(msg) && canRetryOnline(video)) {
                        notePlanRefused(video, previewAccess); // último plano da escada também conta contra a saúde
                    }
                    if (attempt == 0 && isFormatError(e) && canRetryOnline(video)) {
                        // O seletor padrão não encontrou formato: vai direto ao compatível.
                        resolveAndPlayPreview(video, gen, MAX_ONLINE_ATTEMPTS - 1);
                        return;
                    }
                    // Limpa a superfície e o título: não deixa o quadro do vídeo
                    // anterior aparecendo para o vídeo novo que falhou.
                    boolean localVideo = video.isLocalFile()
                            || (downloadStore != null && downloadStore.isDownloaded(video.id));
                    // Nunca o texto cru do yt-dlp na tela: o operador vê uma
                    // mensagem clara (o motivo técnico fica no log).
                    String failure = localVideo ? previewFailureMessage(video, true)
                            : isFormatError(e) ? formatFailureMessage(video)
                            : previewFailureMessage(video, false);
                    mediaTo(previewMedia.get(), MediaState.FAILED, failure);
                    stopPreview();
                    resetPreviewSession();
                    onError.accept(failure);
                });
                return;
            }
            if (gen != previewGen.get()) {
                return;
            }
            Platform.runLater(() -> {
                if (gen == previewGen.get() && previewLoading.get()) {
                    previewStatus.set(stream.local() ? "Abrindo o player..." : "Baixando os primeiros segundos...");
                }
            });
            // Online: quem baixa é o app (relay local). Espera só os primeiros
            // bytes — o suficiente para o VLC começar — e segue baixando o resto
            // enquanto o vídeo toca.
            RelaySession relay = null;
            if (!stream.local()) {
                long openedAt = System.nanoTime();
                try {
                    relay = relay().open(stream, previewRecovery(video, gen));
                } catch (RuntimeException e) {
                    String why = messageOf(e);
                    boolean circuit = e instanceof MediaRelay.CircuitOpenException;
                    Platform.runLater(() -> {
                        if (gen != previewGen.get()) {
                            return;
                        }
                        Diag.log("play", "Prévia " + video.id + ": buffer local falhou: " + why);
                        if (circuit) {
                            previewCircuitOpen = true;
                        }
                        handlePreviewFailure();
                    });
                    return;
                }
                boolean ready = relay.awaitReady(RELAY_START_WAIT_MS);
                if (gen != previewGen.get()) {
                    relay.closeAsync();
                    Diag.log("play", "Prévia " + video.id + ": pedido anterior descartado (outro vídeo foi pedido)");
                    return;
                }
                if (!ready && relay.error() != null) {
                    String why = relay.error();
                    relay.closeAsync();
                    Platform.runLater(() -> {
                        if (gen != previewGen.get()) {
                            return;
                        }
                        Diag.log("play", "Prévia " + video.id + ": servidor de vídeo recusou: " + why);
                        boolean refused = isLinkRefused(why);
                        if (refused) {
                            previewRefused = true;
                        }
                        if (refused && canRetryOnline(video) && previewAccess + 1 < accessStepCount()) {
                            retryPreviewWithNextAccess(video, why);
                            return;
                        }
                        if (refused && canRetryOnline(video)) {
                            notePlanRefused(video, previewAccess); // último plano da escada também conta contra a saúde
                        }
                        handlePreviewFailure();
                    });
                    return;
                }
                Diag.log("play", "Prévia " + video.id + (ready
                        ? ": primeiros bytes no buffer em " + (System.nanoTime() - openedAt) / 1_000_000 + " ms"
                        : ": primeiros bytes ainda chegando; o " + engineLabel() + " já vai abrir o relay")
                        + " (" + relay.describe() + ")");
            }
            awaitReleases();
            RelaySession finalRelay = relay;
            Platform.runLater(() -> {
                if (gen != previewGen.get()) {
                    closeRelay(finalRelay);
                    return;
                }
                beginPreviewPlayback(gen, video, stream, finalRelay, attempt);
            });
        });
    }

    /**
     * Prazo total de início da prévia (clique → primeiro quadro): vencido, a
     * tentativa em andamento é dada como falha final (sem entrar na escada de
     * tentativas) e o operador vê o aviso. Antes era só o prazo de preparação
     * de cada tentativa (100 s), e a escada podia somar vários prazos: um
     * yt-dlp ou um download que não responde prendia a prévia em "Tentando
     * outro formato de vídeo..." por muito tempo.
     */
    private void armPreviewDeadline(long gen, int attempt) {
        stopPreviewDeadline();
        long token = ++previewAttemptToken;
        long left = previewDeadlineAt <= 0
                ? START_TOTAL_DEADLINE_MS
                : Math.max(0, previewDeadlineAt - System.currentTimeMillis());
        previewDeadline = new Timeline(new KeyFrame(Duration.millis(left), e -> {
            stopPreviewDeadline();
            if (gen != previewGen.get() || token != previewAttemptToken || !previewLoading.get()) {
                return;
            }
            Video video = previewVideo.get();
            Diag.log("play", "Prévia " + (video == null ? "?" : video.id) + ": o vídeo não começou em "
                    + StartDeadline.describe(START_TOTAL_DEADLINE_MS) + " (prazo esgotado, tentativa " + attempt + ")");
            previewDeadlineHit = true;
            previewFailureToken = -1; // esta tentativa ainda não teve falha tratada
            handlePreviewFailure();
        }));
        previewDeadline.setCycleCount(1);
        previewDeadline.play();
    }

    private void stopPreviewDeadline() {
        if (previewDeadline != null) {
            previewDeadline.stop();
            previewDeadline = null;
        }
    }

    /** Manda a prévia tocar com o que o relay já tem no buffer (os primeiros bytes). */
    private void beginPreviewPlayback(long gen, Video video, ResolvedStream stream, RelaySession relay, int attempt) {
        if (gen != previewGen.get()) {
            closeRelay(relay);
            return;
        }
        if (previewSession == null) {
            previewSession = newPreviewSession();
        }
        previewAttempt = attempt;
        previewFramesAtStart = previewFrames.frameCount();
        stopPreviewDeadline();
        previewStatus.set("Abrindo o player...");
        previewStreamLocal = stream.local();
        previewMediaToken++;
        closeRelay(previewRelay);
        previewRelay = relay;
        previewStream = stream;
        updatePreviewTelemetry(0, 0, 0);
        long total = relay != null ? relay.totalBytes() : stream.totalBytes();
        previewTotalBytes = total;
        previewBuffer.start(total);
        PlaybackSource source = relay != null
                ? PlaybackSource.online(relay.videoUrl(), relay.audioUrl(), total)
                : PlaybackSource.local(stream.localFile());
        Diag.log("play", "Prévia " + video.id + ": tentativa " + attempt + " (" + profileLabel(stream, relay) + ")");
        PlaybackEngine session = previewSession;
        long resumeAt = previewResumeMillis;
        previewBuffering = false;
        // O volume é o último escolhido pelo operador (o controle deslizante da
        // prévia), não o valor antigo que ficou no arquivo de configurações.
        boolean ok = session.play(source, previewVolume);
        Diag.log("play", "Prévia " + video.id + ": " + engineLabel() + " " + (ok ? "aceitou o stream" : "recusou o stream")
                + " (volume " + previewVolume + "%)");
        if (!ok) {
            handlePreviewFailure();
        } else {
            mediaTo(previewMedia.get(), MediaState.OPENING, "player aberto — tentativa " + attempt
                    + " (" + profileLabel(stream, relay) + ")");
            previewRefused = false;
            previewResumeMillis = 0;
            if (resumeAt > 0) {
                // Troca de formato/qualidade no meio do vídeo: continua do mesmo ponto.
                previewTime.set(resumeAt);
                session.seek(resumeAt);
                previewBuffer.onSeek(resumeAt, previewSeekBase(resumeAt));
                previewBuffered.set(Math.max(resumeAt, previewBuffered.get()));
                Diag.log("play", "Prévia " + video.id + ": retomando de " + resumeAt + " ms");
            }
            armPreviewWatchdog(gen, attempt, session);
            armQualityWatch(gen, attempt, session);
            armPreviewContentWatch(gen, attempt, session);
        }
    }

    /**
     * Vigia o início da prévia: o VLC pode aceitar a URL e ficar carregando
     * para sempre (os vídeos que "travam"). Enquanto o vídeo não começa, confere
     * a cada WATCH_POLL_MS se o VLC está lendo bytes; se ficar STALL_TIMEOUT_MS
     * sem ler nada, considera falha e deixa a escada de tentativas agir. Um
     * stream lento mas que está carregando não é interrompido.
     */
    private void armPreviewWatchdog(long gen, int attempt, PlaybackEngine session) {
        stopPreviewWatch();
        long[] state = {System.currentTimeMillis(), -1, System.currentTimeMillis(), -1};
        previewWatch = new Timeline(new KeyFrame(Duration.millis(WATCH_POLL_MS), e -> {
            Video video = previewVideo.get();
            if (gen != previewGen.get() || previewAttempt != attempt || video == null || previewSession != session) {
                stopPreviewWatch();
                return;
            }
            // Só para o vigia quando a prévia realmente começou: o tempo anda ou
            // os quadros chegam ao player. O VLC diz "tocando" enquanto ainda
            // abre o stream; se nada chegar, isto vira falha e a escada de
            // tentativas continua (antes podia ficar preso em "Tentando outro
            // formato de vídeo...").
            if (previewTime.get() >= Math.max(STARTED_MS, previewStartPos + STARTED_MS)
                    || previewFrames.frameCount() > previewFramesAtStart) {
                stopPreviewWatch();
                previewDeadlineAt = 0; // começou: o prazo total de início foi cumprido
                stopPreviewDeadline();
                return;
            }
            long now = System.currentTimeMillis();
            long read = session.readBytes();
            RelaySession relay = previewRelay;
            long buffered = relay == null ? -1 : relay.downloadedBytes();
            // Conta como progresso o VLC ler bytes novos ou o relay baixar mais
            // (rede lenta não é VLC travado).
            if (read > state[1] || buffered > state[3]) {
                state[1] = Math.max(state[1], read);
                state[3] = Math.max(state[3], buffered);
                state[0] = now;
            }
            if (now - state[0] >= STALL_TIMEOUT_MS || now - state[2] >= START_HARD_LIMIT_MS) {
                Diag.log("play", "Prévia " + video.id + ": o vídeo não começou a tocar (sem leitura nova há "
                        + (now - state[0]) / 1000 + " s, tentativa " + attempt + ")");
                stopPreviewWatch();
                handlePreviewFailure();
            }
        }));
        previewWatch.setCycleCount(Timeline.INDEFINITE);
        previewWatch.play();
    }

    private void stopPreviewWatch() {
        if (previewWatch != null) {
            previewWatch.stop();
            previewWatch = null;
        }
    }

    /** Mesmo vigia da prévia para a tela do show. */
    private void armShowWatchdog(long gen, int attempt, PlaybackEngine session) {
        stopShowWatch();
        // state: [0] último progresso, [1] bytes lidos, [2] início, [3] bytes baixados, [4] tocando sem quadros desde
        long[] state = {System.currentTimeMillis(), -1, System.currentTimeMillis(), -1, 0};
        showWatch = new Timeline(new KeyFrame(Duration.millis(WATCH_POLL_MS), e -> {
            Video video = showVideo.get();
            if (gen != showGen.get() || showAttempt != attempt || video == null || !showActive.get() || showSession != session) {
                stopShowWatch();
                return;
            }
            boolean started = showTime.get() >= STARTED_MS || session.isPlaying();
            boolean hasFrames = !frameMode || liveFrames.frameCount() > showFramesAtStart;
            if (started && hasFrames) {
                stopShowWatch();
                showDeadlineAt = 0; // começou: o prazo total de início foi cumprido
                stopShowDeadline();
                return;
            }
            long now = System.currentTimeMillis();
            if (started) {
                // O player diz que está tocando, mas o VLC ainda não entregou
                // nenhum quadro ao sink: espera um instante de tolerância e, se
                // não vier nada, repete com o player tradicional.
                if (state[4] == 0) {
                    state[4] = now;
                } else if (now - state[4] >= FRAME_GRACE_MS) {
                    Diag.log("play", "Show " + video.id + ": o player está tocando mas não entregou quadros em "
                            + (now - state[4]) + " ms (modo quadro a quadro, tentativa " + attempt + ")");
                    stopShowWatch();
                    fallbackFromFrameMode(video, "tocando sem quadros");
                }
                return;
            }
            long read = session.readBytes();
            RelaySession relay = showRelay;
            long buffered = relay == null ? -1 : relay.downloadedBytes();
            if (read > state[1] || buffered > state[3]) {
                state[1] = Math.max(state[1], read);
                state[3] = Math.max(state[3], buffered);
                state[0] = now;
            }
            if (now - state[0] >= STALL_TIMEOUT_MS || now - state[2] >= START_HARD_LIMIT_MS) {
                Diag.log("play", "Show " + video.id + ": o vídeo não começou a tocar (sem leitura nova há "
                        + (now - state[0]) / 1000 + " s, tentativa " + attempt + ")");
                stopShowWatch();
                handleShowFailure("O vídeo não começou a tocar a tempo.");
            }
        }));
        showWatch.setCycleCount(Timeline.INDEFINITE);
        showWatch.play();
    }

    private void stopShowWatch() {
        if (showWatch != null) {
            showWatch.stop();
            showWatch = null;
        }
    }

    /**
     * Prazo total do início do show (clique → primeiro quadro, Fase D): vencido,
     * o show desiste de todas as tentativas e mostra a falha na tela — não fica
     * tentando formatos/planos indefinidamente.
     */
    private void armShowDeadline() {
        stopShowDeadline();
        long token = ++showDeadlineToken;
        long left = showDeadlineAt <= 0
                ? START_TOTAL_DEADLINE_MS
                : Math.max(0, showDeadlineAt - System.currentTimeMillis());
        showDeadline = new Timeline(new KeyFrame(Duration.millis(left), e -> {
            stopShowDeadline();
            // O prazo vale para o início inteiro, inclusive as retentativas: cada
            // troca de formato, de plano de acesso ou de modo de exibição
            // incrementa showGen, e antes isso desarmava o prazo — a escada
            // podia somar 6 s por tentativa, cookies renovados e outros clientes
            // e passar de 50 s. Só "começou a tocar" (showLoading=false) ou um
            // pedido novo (outro token) encerram a contagem.
            if (!deadlineApplies(token, showDeadlineToken, showActive.get(), showLoading.get())) {
                return;
            }
            Video video = showVideo.get();
            Diag.log("play", "Show " + (video == null ? "?" : video.id) + ": o vídeo não começou em "
                    + StartDeadline.describe(START_TOTAL_DEADLINE_MS) + " (prazo esgotado, tentativa " + showAttempt + ")");
            showDeadlineHit = true;
            showFailureAttempt = -1; // o prazo vale como uma falha nova desta tentativa
            handleShowFailure("O vídeo não começou a tocar a tempo.");
        }));
        showDeadline.setCycleCount(1);
        showDeadline.play();
    }

    private void stopShowDeadline() {
        if (showDeadline != null) {
            showDeadline.stop();
            showDeadline = null;
        }
    }

    // ------------------------------------------------ vigia de conteúdo (Fase D)

    /**
     * Vigia de conteúdo da prévia: depois que o vídeo começou, confere a cada
     * meio segundo se o tempo e os quadros avançam. Parado por 3 s (tocando, não
     * pausado) → reposiciona o player no ponto atual; continua parado por 6 s →
     * reabre o stream no mesmo ponto (próxima tentativa); continua por mais 6 s
     * → desiste e mostra a falha. Esperar buffer com a rede entregando não
     * conta como travamento (é rede lenta: quem age é a qualidade adaptativa).
     */
    private void armPreviewContentWatch(long gen, int attempt, PlaybackEngine session) {
        stopPreviewContentWatch();
        previewContentWatchdog = new ContentWatchdog();
        previewContentWatch = new Timeline(new KeyFrame(Duration.millis(CONTENT_POLL_MS), e -> {
            Video video = previewVideo.get();
            if (gen != previewGen.get() || previewAttempt != attempt || video == null || previewSession != session
                    || previewLoading.get()) {
                stopPreviewContentWatch();
                return;
            }
            RelaySession relay = previewRelay;
            ContentWatchdog.Verdict v = previewContentWatchdog.sample(new ContentWatchdog.Sample(
                    System.currentTimeMillis(), previewTime.get(), previewFrames.frameCount(),
                    session.isPlaying(), session.isPaused(), previewBuffering,
                    relay == null ? -1 : relay.downloadedBytes(), session.readBytes()));
            switch (v.action()) {
                case NONE -> {
                    // Voltou a tocar sozinho depois de um empurrão: sai de RECOVERING.
                    MediaSession media = previewMedia.get();
                    if (media != null && media.state() == MediaState.RECOVERING && !previewContentWatchdog.frozen()
                            && session.isPlaying() && !session.isPaused()) {
                        media.to(MediaState.PLAYING, "voltou a tocar depois do empurrão");
                    }
                }
                case NUDGE -> {
                    long pos = previewTime.get();
                    Diag.log("play", "Prévia " + video.id + ": o vídeo parou (" + v.reason()
                            + ") — reposicionando o player em " + pos + " ms");
                    mediaTo(previewMedia.get(), MediaState.RECOVERING, "congelou: " + v.reason()
                            + " — reposicionando o player em " + pos + " ms");
                    previewContentWatchdog.onNudgeApplied();
                    seekPreview(pos);
                }
                case REOPEN -> {
                    long pos = previewTime.get();
                    stopPreviewContentWatch();
                    if (previewFreezeReopens >= MAX_FREEZE_REOPENS) {
                        Diag.log("play", "Prévia " + video.id + ": " + v.reason() + " — desistindo");
                        previewFroze = true;
                        handlePreviewError(frozenPreviewMessage(video));
                        return;
                    }
                    previewFreezeReopens++;
                    previewFroze = true;
                    Diag.log("play", "Prévia " + video.id + ": " + v.reason() + " — reabrindo o stream em " + pos + " ms");
                    mediaTo(previewMedia.get(), MediaState.RECOVERING, "congelou: " + v.reason()
                            + " — reabrindo o stream em " + pos + " ms");
                    previewResumeMillis = pos;
                    previewTime.set(pos);
                    previewFailureToken = -1;
                    handlePreviewFailure();
                }
                case GIVE_UP -> {
                    Diag.log("play", "Prévia " + video.id + ": " + v.reason() + " — desistindo");
                    stopPreviewContentWatch();
                    previewFroze = true;
                    handlePreviewError(frozenPreviewMessage(video));
                }
            }
        }));
        previewContentWatch.setCycleCount(Timeline.INDEFINITE);
        previewContentWatch.play();
    }

    private void stopPreviewContentWatch() {
        if (previewContentWatch != null) {
            previewContentWatch.stop();
            previewContentWatch = null;
        }
    }

    /** Mesmo vigia de conteúdo da prévia para a tela do show. */
    private void armShowContentWatch(long gen, int attempt, PlaybackEngine session) {
        stopShowContentWatch();
        showContentWatchdog = new ContentWatchdog();
        showContentWatch = new Timeline(new KeyFrame(Duration.millis(CONTENT_POLL_MS), e -> {
            Video video = showVideo.get();
            if (gen != showGen.get() || showAttempt != attempt || video == null || !showActive.get()
                    || showSession != session || showLoading.get()) {
                stopShowContentWatch();
                return;
            }
            RelaySession relay = showRelay;
            long frames = (frameMode ? liveFrames : showFrames).frameCount();
            ContentWatchdog.Verdict v = showContentWatchdog.sample(new ContentWatchdog.Sample(
                    System.currentTimeMillis(), showTime.get(), frames,
                    session.isPlaying(), session.isPaused(), showBuffering,
                    relay == null ? -1 : relay.downloadedBytes(), session.readBytes()));
            switch (v.action()) {
                case NONE -> {
                    MediaSession media = showMedia.get();
                    if (media != null && media.state() == MediaState.RECOVERING && !showContentWatchdog.frozen()
                            && session.isPlaying() && !session.isPaused()) {
                        media.to(MediaState.PLAYING, "voltou a tocar depois do empurrão");
                    }
                }
                case NUDGE -> {
                    long pos = showTime.get();
                    Diag.log("play", "Show " + video.id + ": o vídeo parou (" + v.reason()
                            + ") — reposicionando o player em " + pos + " ms");
                    mediaTo(showMedia.get(), MediaState.RECOVERING, "congelou: " + v.reason()
                            + " — reposicionando o player em " + pos + " ms");
                    showContentWatchdog.onNudgeApplied();
                    showSeek(pos);
                }
                case REOPEN -> {
                    long pos = showTime.get();
                    stopShowContentWatch();
                    if (showFreezeReopens >= MAX_FREEZE_REOPENS) {
                        Diag.log("play", "Show " + video.id + ": " + v.reason() + " — desistindo");
                        showFroze = true;
                        failShow(frozenFailureMessage(video));
                        return;
                    }
                    showFreezeReopens++;
                    showFroze = true;
                    Diag.log("play", "Show " + video.id + ": " + v.reason() + " — reabrindo o stream em " + pos + " ms");
                    mediaTo(showMedia.get(), MediaState.RECOVERING, "congelou: " + v.reason()
                            + " — reabrindo o stream em " + pos + " ms");
                    showStartMillis = Math.max(showStartMillis, pos);
                    showSeekStart = false;
                    showTime.set(showStartMillis);
                    showFailureAttempt = -1;
                    handleShowFailure("O vídeo travou e não voltou a tocar.", showAttempt + 1, false);
                }
                case GIVE_UP -> {
                    Diag.log("play", "Show " + video.id + ": " + v.reason() + " — desistindo");
                    stopShowContentWatch();
                    showFroze = true;
                    failShow(frozenFailureMessage(video));
                }
            }
        }));
        showContentWatch.setCycleCount(Timeline.INDEFINITE);
        showContentWatch.play();
    }

    private void stopShowContentWatch() {
        if (showContentWatch != null) {
            showContentWatch.stop();
            showContentWatch = null;
        }
    }

    // ------------------------------------------------ qualidade adaptativa (Fase 2)

    private void stopQualityWatch() {
        if (qualityWatch != null) {
            qualityWatch.stop();
            qualityWatch = null;
        }
    }

    /**
     * Vigia da qualidade adaptativa: a cada segundo mede a velocidade real do
     * download e o buffer à frente, na prévia e no show. Se a rede não entrega
     * o suficiente para o tempo real do vídeo em duas medições seguidas, o vídeo
     * continua do mesmo ponto numa qualidade menor (1080p → 720p → 480p → 360p);
     * se a rede sobra (o dobro do necessário e buffer à frente de 15 s) em três
     * medições seguidas, sobe um degrau até o máximo da Administração. As duas
     * direções respeitam a espera de 15 s e têm limite por vídeo, e cada
     * validação/mudança vai para o palco.log.
     */
    private void armQualityWatch(long gen, int attempt, PlaybackEngine session) {
        boolean show = showSession == session;
        stopQualityWatch();
        qualityWatchArmedAt = System.currentTimeMillis();
        qualityWatch = new Timeline(new KeyFrame(Duration.millis(QUALITY_POLL_MS), e -> {
            if (show) {
                Video video = showVideo.get();
                RelaySession relay = showRelay;
                if (gen != showGen.get() || showAttempt != attempt || video == null || !showActive.get()
                        || showSession != session || showLoading.get()) {
                    stopQualityWatch();
                    return;
                }
                if (relay != null && showPlaying.get()) {
                    evaluateQuality(true, video, relay, showTime.get(), showLength.get());
                }
            } else {
                Video video = previewVideo.get();
                RelaySession relay = previewRelay;
                if (gen != previewGen.get() || previewAttempt != attempt || video == null
                        || previewSession != session || previewLoading.get()) {
                    stopQualityWatch();
                    return;
                }
                if (relay != null && previewPlaying.get()) {
                    evaluateQuality(false, video, relay, previewTime.get(), previewLength.get());
                }
            }
        }));
        qualityWatch.setCycleCount(Timeline.INDEFINITE);
        qualityWatch.play();
    }

    /**
     * Valida a rede a cada segundo e ajusta a qualidade nos dois sentidos:
     * <ul>
     *   <li>rede apertada (entrega menos que o tempo real e o buffer à frente
     *       está curto) em dois avisos seguidos → desce um degrau
     *       (1080 → 720 → 480 → 360), no máximo 3 vezes por vídeo;</li>
     *   <li>rede sobrando para o próximo degrau (entrega a folga de
     *       {@link #upMargin(int, int)} — 1,15x o tamanho real do próximo
     *       degrau — e o buffer à frente passa de 15 s) em três avisos
     *       seguidos → sobe um degrau, até o máximo da Administração, no
     *       máximo 4 vezes por vídeo.</li>
     * </ul>
     * A validação (velocidade, necessidade, folga e buffer à frente) vai para o
     * palco.log a cada 10 s, e cada mudança de qualidade registra o motivo.
     */
    private void evaluateQuality(boolean show, Video video, RelaySession relay, long posMs, long lengthMs) {
        long total = relay.totalBytes();
        double speed = relay.videoSpeedBps();
        int current = show ? showQualityHeight : previewQualityHeight;
        int maxHeight = settings.get().maxHeight;
        int eff = current > 0 ? current : maxHeight;
        double need = total > 0 && lengthMs > 0 ? total / (lengthMs / 1000.0) : 0; // bytes/s para tocar em tempo real
        // Buffer à frente em segundos de vídeo: o maior entre o que já foi
        // baixado menos o que o VLC leu e o que já foi baixado menos a posição
        // de reprodução. O segundo é mais fiel quando o VLC adianta leitura
        // (arquivo local rápido, cache do player) e o primeiro quando o player
        // está com o buffer cheio.
        double downloadedSec = need > 0 ? (relay.downloadedBytes() / (double) total) * (lengthMs / 1000.0) : 0;
        double aheadSec = need > 0 ? Math.max(relay.videoAheadBytes() / need,
                Math.max(0, downloadedSec - posMs / 1000.0)) : 0;
        // Tela do operador: resolução, formato, taxa medida, taxa necessária e buffer, a cada segundo.
        if (show) {
            updateShowTelemetry(speed, need, aheadSec);
        } else {
            updatePreviewTelemetry(speed, need, aheadSec);
        }
        if (total <= 0 || lengthMs <= 0 || speed <= 0) {
            return;
        }
        double margin = speed / need; // quantas vezes a rede entrega o necessário
        // Guarda a velocidade medida para a escolha inicial do próximo vídeo.
        lastMeasuredBps = lastMeasuredBps <= 0 ? speed : lastMeasuredBps * 0.6 + speed * 0.4;
        long now = System.currentTimeMillis();
        boolean settled = now - qualityWatchArmedAt >= 3_500;
        boolean tight = margin < 1.15 && aheadSec < QUALITY_LOW_BUFFER_S;
        int higher = nextHigherHeight(eff, maxHeight);
        boolean roomy = higher > 0 && margin >= upMargin(eff, higher) && aheadSec >= QUALITY_GOOD_BUFFER_S;
        boolean manual = show && showManualQuality > 0;

        // Validação da rede no log (a cada 10 s), com o veredito do momento.
        if (settled && now - lastNetworkLogAt >= NETWORK_LOG_INTERVAL_MS) {
            lastNetworkLogAt = now;
            boolean plenty = roomy || (higher == 0 && margin >= QUALITY_GOOD_SPEED_X && aheadSec >= QUALITY_GOOD_BUFFER_S);
            String verdict = (tight ? "rede apertada" : plenty ? "rede boa" : "rede adequada")
                    + (manual ? " (qualidade manual)" : "");
            Diag.log("play", (show ? "Show " : "Prévia ") + video.id + ": rede validada — "
                    + kbPerSec(speed) + ", precisa de " + kbPerSec(need) + " (" + String.format(Locale.ROOT, "%.1fx", margin)
                    + "), buffer à frente " + String.format(Locale.ROOT, "%.1f", aheadSec) + " s, qualidade "
                    + eff + "p — " + verdict);
        }

        // Qualidade manual escolhida na tela do operador: a rede continua sendo
        // medida e registrada, mas quem manda na qualidade é o operador.
        if (manual) {
            return;
        }

        // Avisos seguidos: rede apertada (descer) e rede sobrando (subir).
        int downshifts = show ? showDownshifts : previewDownshifts;
        int upshifts = show ? showUpshifts : previewUpshifts;
        long lastAt = show ? showLastDownshiftAt : previewLastDownshiftAt;
        int prev = show ? showLowSpeedTicks : previewLowSpeedTicks;
        int ticks = tight && eff > 360 && downshifts < MAX_DOWNSHIFTS ? prev + 1 : 0;
        if (show) {
            showLowSpeedTicks = ticks;
        } else {
            previewLowSpeedTicks = ticks;
        }
        int prevGood = show ? showGoodSpeedTicks : previewGoodSpeedTicks;
        int goodTicks = roomy && higher > 0 && upshifts < MAX_UPSHIFTS ? prevGood + 1 : 0;
        if (show) {
            showGoodSpeedTicks = goodTicks;
        } else {
            previewGoodSpeedTicks = goodTicks;
        }
        int target = qualityTarget(margin, aheadSec, eff, maxHeight, settled, posMs, lengthMs,
                ticks, goodTicks, downshifts, upshifts, now - lastAt);
        if (target <= 0 || target == eff) {
            return;
        }
        if (target < eff) {
            String why = String.format(Locale.ROOT, "rede a %s (precisa de %s), buffer à frente de %.1f s",
                    kbPerSec(speed), kbPerSec(need), aheadSec);
            if (show) {
                requestShowQualityChange(video, target, why, false, false);
            } else {
                downshiftPreview(video, target, posMs, why, now);
            }
        } else {
            String why = String.format(Locale.ROOT,
                    "rede boa a %s (precisa de %s, %.1fx de folga), buffer à frente de %.1f s",
                    kbPerSec(speed), kbPerSec(need), margin, aheadSec);
            if (show) {
                requestShowQualityChange(video, target, why, true, false);
            } else {
                upshiftPreview(video, target, posMs, why, now);
            }
        }
    }

    /**
     * Decisão da qualidade adaptativa: devolve a altura para onde trocar, ou 0
     * para manter a atual. Função pura para poder ser testada sem players.
     *
     * <p>Descer: rede entregando menos de 1,15x o necessário e buffer à frente
     * curto em 2 avisos seguidos (2 s), vídeo já andando, até 3 quedas por vídeo
     * e nunca abaixo de 360p. Subir: rede entregando a folga do próximo degrau
     * ({@link #upMargin(int, int)}: 1,15x o tamanho real dele — 360→480 1,92x,
     * 480→720 2,3x, 720→1080 2,11x) e buffer à frente de 15 s em 3 avisos
     * seguidos (3 s), posição >= 5 s, mais de 20 s por tocar, até 4 subidas por
     * vídeo e nunca acima do máximo configurado. As duas direções exigem 3,5 s
     * de medição e 15 s desde a última troca.</p>
     */
    static int qualityTarget(double margin, double aheadSec, int eff, int maxHeight, boolean settled,
                             long posMs, long lengthMs, int lowTicks, int goodTicks,
                             int downshifts, int upshifts, long sinceLastChangeMs) {
        if (!settled || sinceLastChangeMs < QUALITY_COOLDOWN_MS || eff <= 0) {
            return 0;
        }
        boolean tight = margin < 1.15 && aheadSec < QUALITY_LOW_BUFFER_S;
        int higher = nextHigherHeight(eff, maxHeight);
        boolean roomy = higher > 0 && margin >= upMargin(eff, higher) && aheadSec >= QUALITY_GOOD_BUFFER_S;
        if (tight && lowTicks >= 2 && posMs >= 500 && downshifts < MAX_DOWNSHIFTS) {
            int lower = nextLowerHeight(eff);
            if (lower > 0) {
                return lower;
            }
        }
        if (roomy && goodTicks >= 3 && posMs >= 5_000 && lengthMs - posMs > 20_000
                && upshifts < MAX_UPSHIFTS) {
            return nextHigherHeight(eff, maxHeight);
        }
        return 0;
    }

    private static String kbPerSec(double bytesPerSec) {
        if (bytesPerSec >= 1024 * 1024) {
            return String.format(Locale.ROOT, "%.1f MB/s", bytesPerSec / (1024.0 * 1024.0));
        }
        return String.format(Locale.ROOT, "%.0f KB/s", bytesPerSec / 1024.0);
    }

    /** Resumo da última velocidade medida, para o log da escolha inicial. */
    private String networkSummary() {
        double bps = lastMeasuredBps;
        if (bps <= 0) {
            return "sem medição de rede ainda";
        }
        return "rede medida antes: " + kbPerSec(bps);
    }

    /**
     * Qualidade do show escolhida à mão na tela do operador (0 = automática,
     * pela rede). Vale já para o vídeo que está no ar — a troca prepara o
     * buffer da nova qualidade antes de virar o player — e para os próximos
     * vídeos até o operador voltar para "Automática".
     */
    public void setShowQuality(int height) {
        int h = manualHeight(height, settings.get().maxHeight);
        if (h == showManualQuality) {
            return;
        }
        showManualQuality = h;
        showManualQualityProperty.set(h);
        if (h == 0) {
            Diag.log("play", "Show: qualidade automática (a rede volta a decidir)");
            return;
        }
        Diag.log("play", "Show: qualidade manual escolhida — " + h + "p");
        Video video = showVideo.get();
        if (showActive.get() && video != null && !showFinishedHandled && showQualityHeight != h) {
            requestShowQualityChange(video, h, "escolha manual", h > showQualityHeight, true);
        }
    }

    /**
     * Troca a qualidade do show sem engasgo: enquanto a qualidade atual
     * continua no ar, o app resolve o novo formato, abre o relay e espera o
     * buffer já cobrir a posição atual mais alguns segundos; só então o player
     * troca e retoma do mesmo ponto, lendo do buffer. Vale para a qualidade
     * adaptativa (rede apertada/sobrando) e para a escolha manual.
     */
    private void requestShowQualityChange(Video video, int height, String why, boolean up, boolean manual) {
        long gen = showGen.get();
        long prep;
        synchronized (qualityPrepLock) {
            // Já existe uma preparação para esta mesma qualidade e este mesmo vídeo:
            // o vigia (ou um clique repetido) não pode cancelá-la e recomeçar.
            if (qualityPrepInFlight && qualityPrepHeight == height && qualityPrepTokenGen == gen) {
                return;
            }
            prep = ++qualityPrepGen;
            qualityPrepInFlight = true;
            qualityPrepHeight = height;
            qualityPrepToken = prep;
            qualityPrepTokenGen = gen;
        }
        long lengthMs = showLength.get();
        String previousStatus = showStatus.get();
        long startedAt = System.nanoTime();
        Diag.log("play", "Show " + video.id + ": preparando a qualidade " + height + "p antes de trocar (" + why + ")");
        showStatus.set("Preparando a qualidade " + height + "p (o vídeo continua no ar)...");
        executor.submit(() -> {
            BooleanSupplier cancelled = () -> gen != showGen.get() || !showActive.get() || prep != qualityPrepGen;
            ResolvedStream stream;
            RelaySession relay = null;
            boolean warm = false;
            try {
                // O MESMO plano de acesso que fez o vídeo tocar (padrão, cookies do
                // navegador ou outro cliente do YouTube): a troca de qualidade não
                // pode voltar ao plano padrão, que pode ser justamente o que o
                // servidor recusa (era o que deixava o seletor "Qualidade" sem efeito
                // nos vídeos que só entraram depois da escada de acesso).
                stream = resolveFor(video, height, false, cancelled, showAccess);
                if (cancelled.getAsBoolean()) {
                    finishQualityPrep(prep);
                    return;
                }
                if (!stream.local()) {
                    relay = relay().open(stream, showRecovery(video, gen));
                    if (cancelled.getAsBoolean()) {
                        relay.closeAsync();
                        finishQualityPrep(prep);
                        return;
                    }
                    boolean ready = relay.awaitReady(RELAY_START_WAIT_MS);
                    if (!ready && relay.error() != null) {
                        String error = relay.error();
                        relay.closeAsync();
                        finishQualityPrep(prep);
                        Platform.runLater(() -> qualityPrepFailed(video, height, why, up, manual,
                                "servidor de vídeo recusou (" + error + ")", prep, gen, previousStatus));
                        return;
                    }
                    warm = warmRelayForSwitch(relay, stream, lengthMs, cancelled);
                }
            } catch (Exception e) {
                finishQualityPrep(prep);
                if (cancelled.getAsBoolean()) {
                    return;
                }
                String reason = messageOf(e);
                Platform.runLater(() -> qualityPrepFailed(video, height, why, up, manual, reason, prep, gen,
                        previousStatus));
                return;
            }
            if (cancelled.getAsBoolean()) {
                closeRelay(relay);
                finishQualityPrep(prep);
                return;
            }
            RelaySession prepared = relay;
            boolean warmBuffer = warm || stream.local();
            long tookMs = (System.nanoTime() - startedAt) / 1_000_000;
            Platform.runLater(() -> {
                if (gen != showGen.get() || prep != qualityPrepGen || !showActive.get()) {
                    closeRelay(prepared);
                    finishQualityPrep(prep);
                    return;
                }
                applyPreparedShowQuality(video, height, why, up, manual, stream, prepared, tookMs, warmBuffer);
            });
        });
    }

    /** Libera a preparação em andamento (só se ainda for a mesma; uma preparação mais nova não é afetada). */
    private void finishQualityPrep(long prep) {
        synchronized (qualityPrepLock) {
            if (qualityPrepToken == prep) {
                qualityPrepInFlight = false;
            }
        }
    }

    /**
     * Espera o buffer do relay recém-aberto cobrir a posição atual do vídeo
     * (mais {@link #SWITCH_WARM_LEAD_MS} e {@link #SWITCH_WARM_SPAN_S} segundos
     * de vídeo), até {@link #SWITCH_WARM_TIMEOUT_MS}. O relay baixa em sequência
     * desde o byte 0; quando o download já passou do ponto em que o VLC vai
     * começar, a troca lê tudo do buffer e o vídeo retoma sem esperar a rede.
     * Se o tempo acabar (rede lenta ou vídeo muito longo), a troca acontece do
     * mesmo jeito, como antes.
     */
    private boolean warmRelayForSwitch(RelaySession relay, ResolvedStream stream, long lengthMs,
                                       BooleanSupplier cancelled) {
        long total = relay.totalBytes() > 0 ? relay.totalBytes() : stream.totalBytes();
        if (total <= 0 || lengthMs <= 0) {
            return true; // sem tamanho conhecido não há como medir o buffer: troca direto
        }
        double need = total / (lengthMs / 1000.0);
        long deadline = System.currentTimeMillis() + SWITCH_WARM_TIMEOUT_MS;
        while (!cancelled.getAsBoolean() && relay.error() == null) {
            long pos = showPositionNow();
            long want = Math.min(total, relay.offsetForTime(Math.min(lengthMs, pos + SWITCH_WARM_LEAD_MS), lengthMs)
                    + (long) (need * SWITCH_WARM_SPAN_S));
            if (relay.downloadedBytes() >= want) {
                return true;
            }
            if (System.currentTimeMillis() >= deadline) {
                return false;
            }
            try {
                Thread.sleep(25);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }

    /** Posição atual do show (ms), lida na thread da interface. */
    private long showPositionNow() {
        if (Platform.isFxApplicationThread()) {
            return showTime.get();
        }
        long[] out = new long[1];
        CountDownLatch latch = new CountDownLatch(1);
        Platform.runLater(() -> {
            out[0] = showTime.get();
            latch.countDown();
        });
        try {
            latch.await(500, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return out[0];
    }

    /** Troca de qualidade com o relay já aberto e o buffer pronto: o player novo já lê do buffer. */
    private void applyPreparedShowQuality(Video video, int height, String why, boolean up, boolean manual,
                                          ResolvedStream stream, RelaySession relay, long prepMs,
                                          boolean warmBuffer) {
        finishQualityPrep(qualityPrepToken);
        long posMs = Math.max(0, showTime.get());
        boolean goingUp = height > showQualityHeight;
        Diag.log("play", "Show " + video.id + ": qualidade " + (manual ? "manual" : "adaptativa") + " — " + why + "; "
                + (goingUp ? "subindo" : "descendo") + " para " + height + "p e retomando de " + posMs
                + " ms (" + (warmBuffer
                ? "buffer da nova qualidade pronto em " + prepMs + " ms"
                : "buffer da nova qualidade ainda incompleto; trocando em " + prepMs + " ms para não atrasar") + ")");
        if (!manual) {
            if (up) {
                showUpshifts++;
            } else {
                showDownshifts++;
            }
        }
        showLastDownshiftAt = System.currentTimeMillis();
        showLowSpeedTicks = 0;
        showGoodSpeedTicks = 0;
        showQualityHeight = height;
        showQualityHeightProperty.set(height);
        showStartMillis = posMs;
        showSeekStart = false;
        showAttempt = 0;
        showFailureAttempt = -1;
        showFinishedHandled = false;
        stopShowWatch();
        long gen = showGen.incrementAndGet();
        showLoading.set(true);
        showPlaying.set(false);
        showTime.set(posMs);
        showLength.set(0);
        showBuffered.set(0);
        showTotalBytes = 0;
        showBuffer.reset();
        showStatus.set(manual ? "Trocando para a qualidade " + height + "p (manual)..."
                : (goingUp ? "Melhorando a qualidade (" : "Ajustando a qualidade ao vivo (") + height + "p)...");
        // O player NÃO é recriado na troca: o mesmo libmpv recebe o novo stream
        // com loadfile (beginShowPlayback), mantendo o dispositivo de áudio
        // aberto. Antes o player era liberado e criado de novo, o que fechava e
        // reabria a saída de som e dava uma engasgada no áudio a cada troca
        // (manual ou automática).
        stopShowContentWatch();
        beginShowPlayback(gen, stream, relay);
    }

    /**
     * A preparação da nova qualidade falhou. Se o servidor de vídeo recusou o
     * link (HTTP 403/410), tenta de novo com o próximo plano de acesso — a
     * mesma escada do início do show: cookies do navegador renovados, depois
     * outro cliente do YouTube — enquanto o vídeo continua no ar na qualidade
     * atual. Esgotados os planos, o vídeo fica na qualidade em que estava.
     */
    private void qualityPrepFailed(Video video, int height, String why, boolean up, boolean manual, String reason,
                                   long prep, long gen, String previousStatus) {
        if (gen != showGen.get() || prep != qualityPrepGen || !showActive.get()) {
            finishQualityPrep(prep);
            return;
        }
        finishQualityPrep(prep);
        if (isLinkRefused(reason) && canRetryOnline(video) && showAccess + 1 < accessStepCount()) {
            notePlanRefused(video, showAccess);
            showAccess++;
            resolver.invalidate(video.id);
            Diag.log("play", "Show " + video.id + ": qualidade " + height + "p recusada (" + reason
                    + "); tentando de novo com " + nextPlanLabel(showAccess));
            showStatus.set(previousStatus == null ? "" : previousStatus);
            requestShowQualityChange(video, height, why, up, manual);
            return;
        }
        if (isLinkRefused(reason) && canRetryOnline(video)) {
            notePlanRefused(video, showAccess); // último plano da escada também conta contra a saúde
        }
        abortShowQualityChange(video, height, reason, prep, gen, previousStatus);
    }

    /** A preparação da nova qualidade não deu certo: o vídeo continua na qualidade atual. */
    private void abortShowQualityChange(Video video, int height, String why, long prep, long gen,
                                        String previousStatus) {
        finishQualityPrep(prep);
        if (gen != showGen.get() || prep != qualityPrepGen) {
            return;
        }
        Diag.log("play", "Show " + video.id + ": não deu para preparar a qualidade " + height + "p (" + why
                + "); o vídeo continua em " + showQualityHeight + "p");
        showLastDownshiftAt = System.currentTimeMillis(); // espera o intervalo antes de tentar de novo
        showStatus.set(previousStatus == null ? "" : previousStatus);
    }

    /** Altura manual válida: 0 = automática; senão entre 360 e o máximo da Administração. */
    static int manualHeight(int requested, int maxHeight) {
        if (requested <= 0) {
            return 0;
        }
        int max = maxHeight > 0 ? maxHeight : requested;
        return Math.max(360, Math.min(requested, max));
    }

    /** Resolução aproximada (16:9) de uma altura, usada antes de o primeiro quadro chegar. */
    static String resolutionFor(int height) {
        switch (height) {
            case 2160:
                return "3840×2160";
            case 1440:
                return "2560×1440";
            case 1080:
                return "1920×1080";
            case 720:
                return "1280×720";
            case 480:
                return "854×480";
            case 360:
                return "640×360";
            default:
                return height > 0 ? "?×" + height : "—";
        }
    }

    /** Resolução real do quadro que está no telão (ou a aproximada, antes do primeiro quadro). */
    private String showFrameSize() {
        Image img = frameMode ? liveFrames.image() : showFrames.image();
        if (img != null && img.getWidth() > 0 && img.getHeight() > 0) {
            return Math.round(img.getWidth()) + "×" + Math.round(img.getHeight());
        }
        return resolutionFor(showQualityHeight);
    }

    /** Linha da tela do operador: resolução, formato, taxa da rede, taxa necessária, buffer e qualidade. */
    private void updateShowTelemetry(double speed, double need, double aheadSec) {
        if (!showActive.get() || showVideo.get() == null) {
            return;
        }
        lastShowSpeed = speed;
        lastShowNeed = need;
        lastShowAhead = aheadSec;
        StringBuilder sb = new StringBuilder(showFrameSize());
        sb.append(" · ").append(streamFormatLabel(showStream));
        if (speed > 0) {
            sb.append(" · rede ").append(kbPerSec(speed));
        }
        if (need > 0) {
            sb.append(" · precisa de ").append(kbPerSec(need));
        }
        if (aheadSec > 0) {
            sb.append(" · buffer à frente ").append(String.format(Locale.ROOT, "%.1f s", aheadSec));
        }
        int h = showQualityHeight;
        sb.append(" · ").append(h > 0 ? h + "p" : "—").append(showManualQuality > 0 ? " (manual)" : " (automática)");
        showTelemetry.set(sb.toString());
    }

    /**
     * Troca de qualidade (manual ou automática) chega como um quadro novo com
     * outra resolução. A telemetria é refeita na hora, com a última medição,
     * para a tela do operador mostrar a resolução em uso sem esperar o próximo
     * ciclo de avaliação da rede. Roda na thread da interface (listener da imagem).
     */
    private void refreshShowTelemetryForFrame(Image oldImage, Image newImage) {
        if (newImage == null || oldImage == null || !showActive.get()) {
            return;
        }
        if (Math.round(oldImage.getWidth()) == Math.round(newImage.getWidth())
                && Math.round(oldImage.getHeight()) == Math.round(newImage.getHeight())) {
            return;
        }
        updateShowTelemetry(lastShowSpeed, lastShowNeed, lastShowAhead);
    }

    /** Resolução do quadro que está na prévia (ou a aproximada pela altura, antes do primeiro quadro). */
    private String previewFrameSize() {
        Image img = previewImageView == null ? null : previewImageView.getImage();
        if (img != null && img.getWidth() > 0 && img.getHeight() > 0) {
            return Math.round(img.getWidth()) + "×" + Math.round(img.getHeight());
        }
        return resolutionFor(previewQualityHeight);
    }

    /** Linha da prévia no modal do operador: resolução em uso, formato, taxa da rede, buffer e qualidade. */
    private void updatePreviewTelemetry(double speed, double need, double aheadSec) {
        if (previewVideo.get() == null) {
            previewTelemetry.set("");
            return;
        }
        lastPreviewSpeed = speed;
        lastPreviewNeed = need;
        lastPreviewAhead = aheadSec;
        StringBuilder sb = new StringBuilder(previewFrameSize());
        sb.append(" · ").append(streamFormatLabel(previewStream));
        if (speed > 0) {
            sb.append(" · rede ").append(kbPerSec(speed));
        }
        if (need > 0) {
            sb.append(" · precisa de ").append(kbPerSec(need));
        }
        if (aheadSec > 0) {
            sb.append(" · buffer à frente ").append(String.format(Locale.ROOT, "%.1f s", aheadSec));
        }
        int h = previewQualityHeight;
        sb.append(" · ").append(h > 0 ? h + "p" : "—").append(" (automática)");
        previewTelemetry.set(sb.toString());
    }

    /** Telemetria da prévia refeita na hora em que o quadro muda de resolução (troca automática de qualidade). */
    private void refreshPreviewTelemetryForFrame(Image oldImage, Image newImage) {
        if (newImage == null || oldImage == null || previewVideo.get() == null) {
            return;
        }
        if (Math.round(oldImage.getWidth()) == Math.round(newImage.getWidth())
                && Math.round(oldImage.getHeight()) == Math.round(newImage.getHeight())) {
            return;
        }
        updatePreviewTelemetry(lastPreviewSpeed, lastPreviewNeed, lastPreviewAhead);
    }

    /** Formato do stream em linguagem curta: "DASH (vídeo mp4 + áudio m4a)", "arquivo único mp4", "arquivo local MP4". */
    static String streamFormatLabel(ResolvedStream stream) {
        if (stream == null) {
            return "—";
        }
        if (stream.local()) {
            String name = stream.localFile() == null ? "" : stream.localFile().getFileName().toString();
            int dot = name.lastIndexOf('.');
            return "arquivo local" + (dot >= 0 && dot < name.length() - 1
                    ? " " + name.substring(dot + 1).toUpperCase(Locale.ROOT) : "");
        }
        String v = containerOf(stream.mediaUrl());
        if (stream.hasAudio()) {
            String a = containerOf(stream.audioUrl());
            return "DASH (vídeo" + (v == null ? "" : " " + v) + " + áudio" + (a == null ? "" : " " + a) + ")";
        }
        return "arquivo único" + (v == null ? "" : " " + v);
    }

    /** Contêiner do stream: parâmetro {@code mime=} da URL do googlevideo ou a extensão do caminho. */
    static String containerOf(String url) {
        if (url == null || url.isBlank()) {
            return null;
        }
        int mime = url.indexOf("mime=");
        if (mime >= 0) {
            int end = url.indexOf('&', mime);
            String value = url.substring(mime + 5, end < 0 ? url.length() : end);
            try {
                value = java.net.URLDecoder.decode(value, java.nio.charset.StandardCharsets.UTF_8);
            } catch (RuntimeException ignored) {
                // fica com o texto como veio
            }
            int slash = value.indexOf('/');
            String type = slash >= 0 ? value.substring(slash + 1) : value;
            if (!type.isBlank()) {
                return type.toLowerCase(Locale.ROOT);
            }
        }
        String path = url;
        int query = path.indexOf('?');
        if (query >= 0) {
            path = path.substring(0, query);
        }
        int slash = path.lastIndexOf('/');
        String name = slash >= 0 ? path.substring(slash + 1) : path;
        int dot = name.lastIndexOf('.');
        return dot >= 0 && dot < name.length() - 1 ? name.substring(dot + 1).toLowerCase(Locale.ROOT) : null;
    }

    /** Desce a qualidade da prévia mantendo a posição atual. */
    private void downshiftPreview(Video video, int height, long posMs, String why, long now) {
        changePreviewQuality(video, height, posMs, why, now, false);
    }

    /** Sobe a qualidade da prévia quando a rede está sobrando, mantendo a posição atual. */
    private void upshiftPreview(Video video, int height, long posMs, String why, long now) {
        changePreviewQuality(video, height, posMs, why, now, true);
    }

    private void changePreviewQuality(Video video, int height, long posMs, String why, long now, boolean up) {
        Diag.log("play", "Prévia " + video.id + ": qualidade adaptativa — " + why + "; "
                + (up ? "subindo" : "descendo") + " para " + height + "p e retomando de " + posMs + " ms");
        if (up) {
            previewUpshifts++;
        } else {
            previewDownshifts++;
        }
        previewLastDownshiftAt = now;
        previewLowSpeedTicks = 0;
        previewGoodSpeedTicks = 0;
        previewQualityHeight = height;
        previewResumeMillis = posMs;
        resolver.invalidate(video.id);
        stopPreviewWatch();
        stopPreviewDeadline();
        previewLoading.set(true);
        previewPlaying.set(false);
        previewStatus.set((up ? "Melhorando a qualidade (" : "Ajustando a qualidade (") + height + "p)...");
        previewTime.set(posMs);
        previewLength.set(0);
        previewBuffered.set(0);
        previewTotalBytes = 0;
        previewBuffer.reset();
        // Mesma troca sem recriar o player da prévia: o áudio não corta.
        stopPreviewContentWatch();
        closeRelay(previewRelay);
        previewRelay = null;
        previewStream = null;
        resolveAndPlayPreview(video, previewGen.get(), 0);
    }

    /**
     * Altura máxima para COMEÇAR um vídeo: parte da configuração, mas se a
     * velocidade medida no vídeo anterior não dava para a qualidade máxima, já
     * começa mais leve (não espera o buffer apertar para reagir).
     */
    private int initialQualityHeight() {
        int base = settings.get().maxHeight;
        int manual = showManualQuality;
        if (manual > 0) {
            return Math.min(manual, base);
        }
        return startHeightFor(lastMeasuredBps, base);
    }

    /**
     * Taxa aproximada (bytes/s) que cada altura precisa para tocar em tempo
     * real (H.264/DASH típico do YouTube: 1080p ≈ 4,4–5 Mbps, 720p ≈ 2,4 Mbps).
     * Serve para decidir a altura inicial e a folga necessária para subir um
     * degrau — antes os limites eram fixos e muito acima do necessário (1080p só
     * começava com 2,4 MB/s, quando precisa de ~0,55 MB/s), o que prendia a
     * qualidade automática numa resolução baixa em redes de 5–15 Mbps.
     */
    static double needBpsFor(int height) {
        if (height >= 2160) {
            return 2_200_000;
        }
        if (height >= 1440) {
            return 1_100_000;
        }
        if (height >= 1080) {
            return 550_000;
        }
        if (height >= 720) {
            return 300_000;
        }
        if (height >= 480) {
            return 150_000;
        }
        return 90_000; // 360p ou menos
    }

    /**
     * Altura para começar um vídeo: a maior (até o máximo da Administração)
     * cuja taxa necessária cabe com folga ({@link #START_SAFETY_X}) na
     * velocidade medida. Sem medição, começa no máximo.
     */
    static int startHeightFor(double bps, int maxHeight) {
        if (maxHeight <= 0 || bps <= 0) {
            return maxHeight;
        }
        int best = Math.min(360, maxHeight);
        int[] heights = {360, 480, 720, 1080, 1440, 2160};
        for (int h : heights) {
            if (h > maxHeight) {
                break;
            }
            if (bps >= needBpsFor(h) * START_SAFETY_X) {
                best = h;
            }
        }
        return best;
    }

    /**
     * Folga mínima (rede ÷ necessidade da qualidade atual) para subir de
     * {@code eff} para {@code next}: o suficiente para a taxa que o próximo
     * degrau precisa, com uma pequena margem — não "o dobro do necessário atual".
     */
    static double upMargin(int eff, int next) {
        if (eff <= 0 || next <= 0) {
            return QUALITY_GOOD_SPEED_X;
        }
        return Math.max(1.3, needBpsFor(next) / needBpsFor(eff) * QUALITY_UP_SAFETY_X);
    }

    /** Próximo degrau abaixo (1080 → 720 → 480 → 360); 0 quando não há mais para onde descer. */
    static int nextLowerHeight(int height) {
        if (height > 720) {
            return 720;
        }
        if (height > 480) {
            return 480;
        }
        if (height > 360) {
            return 360;
        }
        return 0;
    }

    /**
     * Próximo degrau acima (360 → 480 → 720 → 1080 → 1440 → 2160), limitado ao
     * máximo configurado na Administração; 0 quando já está no máximo (ou acima
     * dele).
     */
    static int nextHigherHeight(int height, int maxHeight) {
        if (height <= 0) {
            return 0;
        }
        int cap = maxHeight > 0 ? maxHeight : 2160;
        for (int h : new int[]{360, 480, 720, 1080, 1440, 2160}) {
            if (h > height) {
                int next = Math.min(h, cap);
                return next > height ? next : 0;
            }
        }
        return 0;
    }

    /**
     * Re-resolução no meio da reprodução: quando o servidor recusa o link (URL
     * expirada) e não há mais endereços alternativos, a faixa do relay pede
     * endereços novos aqui e continua do mesmo ponto.
     */
    private TrackRecovery showRecovery(Video video, long gen) {
        return () -> {
            BooleanSupplier cancelled = () -> gen != showGen.get() || !showActive.get();
            resolver.invalidate(video.id);
            int quality = showQualityHeight > 0 ? showQualityHeight : settings.get().maxHeight;
            Diag.log("play", "Show " + video.id + ": re-resolvendo o vídeo (link recusado no meio da reprodução)");
            return resolveFor(video, quality, false, cancelled, showAccess);
        };
    }

    private TrackRecovery previewRecovery(Video video, long gen) {
        return () -> {
            BooleanSupplier cancelled = () -> gen != previewGen.get();
            resolver.invalidate(video.id);
            int quality = previewQualityHeight > 0 ? previewQualityHeight : settings.get().maxHeight;
            Diag.log("play", "Prévia " + video.id + ": re-resolvendo o vídeo (link recusado no meio da reprodução)");
            return resolveFor(video, quality, false, cancelled, previewAccess);
        };
    }

    /**
     * O vídeo atual mudou: o próximo item da Fila passa a ser o mais urgente
     * do preparo (link + janela de partida em segundo plano enquanto o atual
     * toca). Quando ele começar, o relay adota esses bytes como começo do
     * cache e o vídeo abre quase na hora.
     */
    private void prefetchNextItem(int index) {
        refreshQueuePrep();
    }

    private void logPreviewStarted() {
        Video video = previewVideo.get();
        if (video == null || previewLoggedAttempt == previewAttempt) {
            return;
        }
        previewLoggedAttempt = previewAttempt;
        Diag.log("play", "Prévia " + video.id + ": começou a tocar " + (System.nanoTime() - previewRequestedAt) / 1_000_000
                + " ms após o pedido (tentativa " + previewAttempt + ")");
        notePlanPlayed(video, previewAccess);
    }

    private void logShowStarted() {
        Video video = showVideo.get();
        if (video == null || showLoggedAttempt == showAttempt) {
            return;
        }
        showLoggedAttempt = showAttempt;
        Diag.log("play", "Show " + video.id + ": começou a tocar " + (System.nanoTime() - showRequestedAt) / 1_000_000
                + " ms após o pedido (tentativa " + showAttempt + ")");
        notePlanPlayed(video, showAccess);
    }

    /**
     * O VLC não tocou o stream (play() recusou ou veio evento de erro): descarta
     * o player e o cache e tenta a próxima forma; esgotadas as tentativas,
     * mostra o erro. O app nunca baixa o vídeo sozinho: download só pela Fila.
     */
    /**
     * O servidor de vídeo recusou o link (HTTP 403/410) ou o YouTube pediu
     * verificação: repete a resolução da prévia com o próximo plano de acesso
     * ({@link #accessPlans()}): primeiro os cookies do navegador renovados,
     * depois outro cliente do YouTube. Mantém o formato e o ponto da prévia.
     */
    private void retryPreviewWithNextAccess(Video video, String why) {
        notePlanRefused(video, previewAccess);
        previewAccess++;
        String plan = nextPlanLabel(previewAccess);
        long resumeAt = Math.max(previewStartPos, previewTime.get());
        previewResumeMillis = resumeAt;
        stopPreviewWatch();
        resolver.invalidate(video.id);
        Diag.log("play", "Prévia " + video.id + ": tentativa " + previewAttempt + " falhou — " + why
                + "; tentando de novo com " + plan);
        mediaTo(previewMedia.get(), MediaState.RECOVERING, "tentativa " + previewAttempt + " falhou — " + why
                + "; tentando de novo com " + plan);
        resetPreviewSession();
        previewLoading.set(true);
        previewPlaying.set(false);
        previewStatus.set("Tentando de novo com " + plan + "...");
        previewTime.set(resumeAt);
        previewLength.set(0);
        previewBuffered.set(0);
        previewTotalBytes = 0;
        previewBuffer.reset();
        resolveAndPlayPreview(video, previewGen.get(), previewAttempt);
    }

    private void handlePreviewFailure() {
        Video video = previewVideo.get();
        if (video == null) {
            return;
        }
        if (previewFailureToken == previewMediaToken) {
            return; // já tratado: o VLC pode emitir mais de um erro para a mesma reprodução
        }
        previewFailureToken = previewMediaToken;
        stopPreviewWatch();
        if (previewDeadlineHit) {
            // Prazo total de início esgotado: não tenta mais nada, mostra o aviso.
            Diag.log("play", "Prévia " + video.id + ": prazo de início esgotado — desistindo");
            stopPreviewDeadline();
            stopPreviewContentWatch();
            resetPreviewSession();
            handlePreviewError(previewDeadlineMessage(video));
            return;
        }
        boolean local = previewStreamLocal;
        Diag.log("play", "Prévia " + video.id + ": tentativa " + previewAttempt + " falhou ("
                + (local ? "arquivo local" : "online") + ")");
        resolver.invalidate(video.id);
        // Recusa do servidor de vídeo (HTTP 403/410) que chegou pelo erro do
        // player, depois da espera pelos primeiros bytes: vale a escada de
        // acesso, não a troca de formato (o mesmo plano seria recusado igual).
        RelaySession failedRelay = previewRelay;
        String relayWhy = failedRelay == null ? null : failedRelay.error();
        if (!local && relayWhy != null && isLinkRefused(relayWhy) && canRetryOnline(video)) {
            previewRefused = true;
            if (previewAccess + 1 < accessStepCount()) {
                retryPreviewWithNextAccess(video, relayWhy);
                return;
            }
            notePlanRefused(video, previewAccess); // último plano da escada também conta contra a saúde
            handlePreviewError(refusedPreviewMessage(video));
            return;
        }
        // Player novo antes de tentar de novo: se o VLC ficou num estado ruim,
        // o mesmo player continuaria recusando o vídeo. O player novo só é
        // criado depois que este terminar de ser liberado.
        resetPreviewSession();
        if (local) {
            // Arquivo no disco: o VLC às vezes reporta erro passageiro ao abrir
            // ou trocar de faixa. Reabre uma vez com player novo (não depende de
            // internet) antes de avisar o operador.
            if (previewLocalRetries < 1) {
                previewLocalRetries++;
                Diag.log("play", "Prévia " + video.id + ": reabrindo o arquivo local com um player novo");
                mediaTo(previewMedia.get(), MediaState.RECOVERING,
                        "arquivo local falhou — reabrindo com um player novo");
                previewLoading.set(true);
                previewPlaying.set(false);
                previewStatus.set("Reabrindo o arquivo...");
                previewTime.set(0);
                previewLength.set(0);
                previewBuffered.set(0);
                previewTotalBytes = 0;
                previewBuffer.reset();
                resolveAndPlayPreview(video, previewGen.get(), previewAttempt);
                return;
            }
            handlePreviewError(previewFailureMessage(video, true));
            return;
        }
        if (!canRetryOnline(video)) {
            handlePreviewError(previewFailureMessage(video, true));
            return;
        }
        if (previewAttempt + 1 < MAX_ONLINE_ATTEMPTS) {
            // Troca de formato sem reiniciar do começo: continua do ponto atual.
            long resumeAt = Math.max(previewStartPos, previewTime.get());
            previewResumeMillis = resumeAt;
            Diag.log("play", "Prévia " + video.id + ": trocando de formato e retomando de " + resumeAt + " ms");
            mediaTo(previewMedia.get(), MediaState.RECOVERING, "tentativa " + previewAttempt
                    + " falhou — trocando de formato e retomando de " + resumeAt + " ms");
            previewLoading.set(true);
            previewPlaying.set(false);
            previewStatus.set("Tentando outro formato de vídeo...");
            previewTime.set(resumeAt);
            previewLength.set(0);
            previewBuffered.set(0);
            previewTotalBytes = 0;
            previewBuffer.reset();
            resolveAndPlayPreview(video, previewGen.get(), previewAttempt + 1);
            return;
        }
        handlePreviewError(previewRefused ? refusedPreviewMessage(video)
                : previewFroze ? frozenPreviewMessage(video)
                : previewCircuitOpen ? circuitPreviewMessage(video)
                : previewFailureMessage(video, false));
    }

    public void togglePreview() {
        if (!ensureEngine()) {
            return;
        }
        if (previewVideo.get() == null) {
            onInfo.accept("Escolha um vídeo e clique em Prévia para tocar no operador.");
            return;
        }
        if (previewLoading.get() || previewSession == null) {
            return;
        }
        previewSession.togglePause();
    }

    public void seekPreview(long millis) {
        if (engineAvailable && previewSession != null && previewVideo.get() != null) {
            long target = Math.max(0, millis);
            long readNow = previewSeekBase(target);
            previewSession.seek(target);
            previewBuffer.onSeek(target, readNow);
            previewBuffered.set(Math.max(target, previewBuffered.get()));
            previewTime.set(target);
        }
    }

    /** Base (em bytes) da barra de buffer da prévia depois de um seek. */
    private long previewSeekBase(long target) {
        RelaySession relay = previewRelay;
        if (relay != null) {
            return relay.offsetForTime(target, previewLength.get());
        }
        return previewSession == null ? -1 : previewSession.readBytes();
    }

    public void stopPreview() {
        mediaEnd(previewMedia.get(), "prévia parada pelo operador");
        previewGen.incrementAndGet();
        stopPreviewWatch();
        stopPreviewDeadline();
        stopPreviewContentWatch();
        previewDeadlineAt = 0;
        previewDeadlineHit = false;
        previewError.set("");
        if (previewSession != null) {
            previewSession.stopAsync();
        }
        closeRelay(previewRelay);
        previewRelay = null;
        previewStream = null;
        previewTelemetry.set("");
        previewLoading.set(false);
        previewPlaying.set(false);
        previewVideo.set(null);
        previewTime.set(0);
        previewLength.set(0);
        previewBuffered.set(0);
        previewFade.set(0);
        previewTotalBytes = 0;
        previewBuffer.reset();
        // Nada de quadro antigo parado atrás do aviso "Nenhum vídeo na prévia".
        previewFrames.clear();
        if (previewImageView != null) {
            previewImageView.setImage(null);
        }
        // Prévia calada: o player do show já pode ser armado de novo com o
        // vídeo mais provável (o do cartão sob o mouse ou o próximo da Fila).
        scheduleCueForCandidate();
    }

    public void setPreviewVolume(int volume) {
        int novo = Math.max(0, Math.min(100, volume));
        boolean mudou = novo != previewVolume;
        previewVolume = novo;
        if (previewSession != null) {
            previewSession.setVolume(previewVolume);
        }
        if (mudou) {
            Diag.log("play", "Volume da prévia: " + previewVolume + "%");
        }
        persistVolumesSoon();
    }

    /** Volume atual da prévia (o próximo vídeo da prévia já começa com ele). */
    public int previewVolume() {
        return previewVolume;
    }

    private void handlePreviewError(String message) {
        // Um único caminho de parada: solta o player (stop + release na mesma
        // fila) e limpa o estado da prévia. Nada de stop e release em paralelo.
        mediaTo(previewMedia.get(), MediaState.FAILED, message == null ? "falha na prévia" : message);
        resetPreviewSession();
        stopPreview();
        previewError.set(message == null ? "" : message);
        onError.accept(message);
    }

    /**
     * O YouTube não liberou nenhum formato tocável para o vídeo agora (o yt-dlp
     * respondeu "Requested format is not available"): costuma ser passageiro
     * (exige um runtime de JavaScript, ver {@link br.com.palco.ytdlp.YtDlp#jsRuntimeOptions()}).
     */
    private static String formatFailureMessage(Video video) {
        String title = video == null || video.displayTitle() == null || video.displayTitle().isBlank()
                ? "o vídeo" : "“" + video.displayTitle() + "”";
        return "O YouTube não liberou os formatos de " + title + " agora. Tente de novo em instantes ou baixe o vídeo pela Fila.";
    }

    /** Mensagem de falha da prévia, conforme a origem que falhou (arquivo ou online). */
    private static String previewFailureMessage(Video video, boolean local) {
        String title = video == null || video.displayTitle() == null || video.displayTitle().isBlank()
                ? "o vídeo" : "“" + video.displayTitle() + "”";
        if (local) {
            if (video != null && video.isLocalFile()) {
                return "Não foi possível tocar o arquivo " + title + " na prévia. Confira se o arquivo ainda está no computador.";
            }
            return "Não foi possível tocar o arquivo baixado de " + title + " na prévia. Baixe o vídeo de novo pela Fila "
                    + "ou remova o download e tente outra vez.";
        }
        return "Não foi possível reproduzir a prévia online. Verifique a conexão ou baixe o vídeo pela Fila "
                + "para tocar do arquivo baixado.";
    }

    // ------------------------------------------------------------- tela do show

    public void playOnShow(Video video) {
        playOnShow(video, 0L);
    }

    /**
     * Coloca o vídeo no ar começando em {@code startMillis} — usado pelo botão
     * "Tocar no Show" da prévia: o telão continua do mesmo ponto que o operador
     * está vendo, em vez de voltar ao início.
     */
    public void playOnShow(Video video, long startMillis) {
        if (video == null) {
            return;
        }
        if (!ensureEngine()) {
            return;
        }
        int index = playlist.playNow(video);
        startShowAt(index, startMillis);
    }

    public void playQueue() {
        if (!ensureEngine()) {
            return;
        }
        if (playlist.items().isEmpty()) {
            onInfo.accept("A fila está vazia. Adicione vídeos pela busca ou toque em “Show” em um vídeo.");
            return;
        }
        startShowAt(0);
    }

    public void startShowAt(int index) {
        startShowAt(index, 0L);
    }

    public void startShowAt(int index, long startMillis) {
        if (!ensureEngine()) {
            return;
        }
        if (index < 0 || index >= playlist.items().size()) {
            onInfo.accept("Não há vídeo nessa posição da fila.");
            return;
        }
        Video video = playlist.items().get(index);
        long wanted = Math.max(0, startMillis);
        if (showActive.get() && showLoading.get() && showVideo.get() != null
                && video.id != null && video.id.equals(showVideo.get().id)
                && Math.abs(showStartMillis - wanted) < 500) {
            return; // já está preparando este mesmo vídeo neste mesmo ponto
        }
        playlist.setCurrentIndex(index);
        // Modo quadro a quadro (padrão): um único decoder alimenta a tela do show
        // e a aba "Ao vivo" com o mesmo quadro. Se o operador desligou a opção na
        // Administração, ou se o modo já falhou nesta execução, usa o player
        // tradicional com o espelho (segundo player).
        frameMode = settings.get().showMirrorFrameExact && !frameFallback;
        showPlayStarted = false;
        clearShowImages();
        long gen = showGen.incrementAndGet();
        stopShowWatch();
        stopQualityWatch();
        stopShowContentWatch();
        showRequestedAt = System.nanoTime();
        showDeadlineAt = StartDeadline.at(System.currentTimeMillis(), START_TOTAL_DEADLINE_MS).deadlineAt();
        showDeadlineHit = false;
        showFreezeReopens = 0;
        showFroze = false;
        showCircuitOpen = false;
        showBuffering = false;
        showLoggedAttempt = -1;
        showFinishedHandled = false;
        showAttempt = 0;
        showAccess = 0;
        showRefused = false;
        showSeekStart = false;
        showQualityHeight = initialQualityHeight();
        showQualityHeightProperty.set(showQualityHeight);
        qualityPrepGen++;
        showDownshifts = 0;
        showUpshifts = 0;
        showLastDownshiftAt = 0; // vídeo novo: a troca do vídeo anterior não conta nesta espera
        showLowSpeedTicks = 0;
        showGoodSpeedTicks = 0;
        showLocalRetries = 0;
        showFailureAttempt = -1;
        // Pedido novo: nada do show anterior (local ou online) pode sobrar aqui —
        // senão uma falha de resolução do vídeo novo era tratada como "reabrir o
        // arquivo local" do vídeo anterior.
        showStreamLocal = false;
        showStreamFile = false;
        showStream = null;
        showFade.set(0);
        Diag.log("play", "Show: " + video.id + " — " + video.displayTitle());
        showVideo.set(video);
        showActive.set(true);
        showLoading.set(true);
        showPlaying.set(false);
        // Clicou em "Tocar no show": este vídeo passa na frente de tudo no preparo
        // (o clique resolve na hora e compartilha o pedido; o preparo continua
        // aquecendo a janela de partida para a próxima vez).
        prioritizePrep(video);
        showStartMillis = Math.max(0, startMillis);
        showTime.set(showStartMillis);
        showLength.set(0);
        showBuffered.set(0);
        showTotalBytes = 0;
        showBuffer.reset();
        showStatus.set("Preparando transmissão...");
        // Prazo total do início (clique → primeiro quadro): vale para a escada
        // inteira; vencido, o show desiste e mostra a falha na tela.
        armShowDeadline();

        // Abre a tela do show já no clique: enquanto o link é resolvido, o
        // telão entra em fullscreen e o vídeo começa assim que estiver pronto.
        try {
            AppSettings s = settings.get();
            boolean sameMonitor = s.operatorScreen == s.showScreen;
            showWindow.showOn(s.showScreen, s.showAlwaysOnTop, s.showHideCursor, sameMonitor);
        } catch (RuntimeException ignored) {
            // a abertura é repetida em beginShowPlayback; erros reais aparecem lá
        }

        // Evita áudio duplicado quando a prévia estava tocando.
        if (previewSession != null && previewSession.isPlaying()) {
            previewSession.pause();
        }
        // Show e espelho recomeçam com players novos: o anterior (que acabou de
        // terminar ou foi interrompido) é liberado antes, sem carregar estado sujo.
        resetShowSessions();

        // A prévia já está tocando ESTE vídeo online pelo relay local: o show
        // assume a mesma sessão (mesmo buffer, mesmo download) — só a tela muda,
        // sem resolver o vídeo de novo nem abrir outro stream.
        AdoptedPreview adopted = takePreviewRelayForShow(video, wanted);
        if (adopted != null) {
            showAccess = previewAccess;
            showDownshifts = previewDownshifts;
            showUpshifts = previewUpshifts;
            int height = previewQualityHeight > 0 ? previewQualityHeight : showQualityHeight;
            showQualityHeight = height;
            showQualityHeightProperty.set(height);
            // Se o link expirar no meio, quem re-resolve agora é o show (com o
            // plano de acesso que fez o vídeo tocar).
            adopted.relay().adoptRecovery(showRecovery(video, gen));
            Diag.log("play", "Show " + video.id + ": assumindo o stream da prévia — só a tela muda (qualidade "
                    + height + "p, plano de acesso " + SourceBroker.labelOf(usedPlan(video, showAccess)) + ", "
                    + adopted.relay().describe() + ")");
            // A sessão de mídia é a mesma da prévia: só a tela muda (handoff).
            MediaSession carried = previewMedia.get();
            if (carried != null && carried.isActive()) {
                carried.handoff("show", "o show assumiu o stream da prévia — só a tela muda");
                showMedia.set(carried);
                previewMedia.set(null); // a sessão agora é do show
            } else {
                openShowMediaSession(video);
            }
            executor.submit(() -> {
                awaitReleases();
                Platform.runLater(() -> {
                    if (gen != showGen.get() || !showActive.get()) {
                        closeRelay(adopted.relay());
                        return;
                    }
                    beginShowPlayback(gen, adopted.stream(), adopted.relay());
                    // Qualidade manual escolhida para o show: vale também para o
                    // stream que veio da prévia (a troca prepara o novo formato
                    // sem tirar o vídeo do ar).
                    if (showManualQuality > 0 && showManualQuality != showQualityHeight) {
                        requestShowQualityChange(video, showManualQuality, "escolha manual",
                                showManualQuality > showQualityHeight, true);
                    }
                });
            });
            return;
        }
        // Player armado: o vídeo pedido já está carregado e pausado no primeiro
        // quadro, no mesmo formato e modo de quadro. Vira o show na hora — sem
        // resolver o link, sem abrir relay, sem recarregar o player.
        CuedShow cued = takeCueForShow(video, wanted);
        if (cued != null) {
            promoteCue(video, cued);
            beginCuedShowPlayback(gen);
            return;
        }
        disarmCue("outro vídeo no show");
        openShowMediaSession(video);
        Diag.log("play", "Show " + video.id + ": qualidade inicial " + showQualityHeight
                + "p (máximo da Administração " + settings.get().maxHeight + "p; " + networkSummary() + ")");
        // O próximo item da fila é pré-carregado (link + primeiros megabytes)
        // assim que este começar a tocar (ver beginShowPlayback).
        resolveShow(video, gen, 0);
    }

    /** Relay da prévia entregue ao show: a mesma sessão (mesmo buffer) e o stream que a resolveu. */
    private record AdoptedPreview(RelaySession relay, ResolvedStream stream) {
    }

    /**
     * Sessão de mídia nova para o show (o vídeo pedido no telão): encerra a
     * anterior, se ainda estava em andamento, e abre a próxima.
     */
    private void openShowMediaSession(Video video) {
        mediaEnd(showMedia.get(), "outro vídeo pedido no show");
        showMedia.set(openMediaSession("show", video));
    }

    /**
     * O show pode assumir o stream que a prévia já está tocando? Só quando é o
     * mesmo vídeo, a prévia está online (relay saudável) e o ponto pedido não
     * está à frente do que a prévia já tocou — assim o player do show lê do
     * buffer que já existe, sem abrir outro download. Função pura, para teste.
     */
    static boolean canAdoptPreviewRelay(String previewVideoId, String showVideoId, boolean previewLocal,
                                        boolean relayHealthy, long previewTimeMs, long startMillis) {
        if (previewVideoId == null || showVideoId == null || !previewVideoId.equals(showVideoId)) {
            return false;
        }
        if (previewLocal || !relayHealthy) {
            return false;
        }
        return startMillis <= Math.max(0, previewTimeMs) + ADOPT_AHEAD_TOLERANCE_MS;
    }

    /**
     * Entrega ao show o relay que a prévia está tocando, quando as condições de
     * {@link #canAdoptPreviewRelay} valem: a sessão sai da prévia sem ser
     * fechada (o player da prévia é parado, o relay continua) e passa a ser do
     * show — mesmo download, mesmo buffer, mesma qualidade. Devolve {@code null}
     * quando não há o que aproveitar; aí o show segue o caminho normal (resolve
     * o vídeo e abre o seu próprio relay).
     */
    private AdoptedPreview takePreviewRelayForShow(Video video, long startMillis) {
        RelaySession relay = previewRelay;
        ResolvedStream stream = previewStream;
        Video current = previewVideo.get();
        boolean local = previewStreamLocal || stream == null || stream.local();
        if (!canAdoptPreviewRelay(current == null ? null : current.id, video == null ? null : video.id,
                local, relay != null && relay.error() == null, previewTime.get(), startMillis)) {
            return null;
        }
        // Tira o relay da prévia sem fechá-lo: a partir daqui quem fecha é o show.
        previewRelay = null;
        previewStream = null;
        return new AdoptedPreview(relay, stream);
    }

    /**
     * Resolve o vídeo do show em segundo plano (tentativa 0 = padrão DASH,
     * 1 = compatível) e, se for online, abre o relay local e espera só os
     * primeiros bytes antes de mandar o VLC tocar.
     */
    private void resolveShow(Video video, long gen, int attempt) {
        boolean compatible = attempt >= 1;
        int quality = showQualityHeight > 0 ? showQualityHeight : settings.get().maxHeight;
        java.util.function.BooleanSupplier cancelled = () -> gen != showGen.get() || !showActive.get();
        executor.submit(() -> {
            ResolvedStream stream;
            try {
                stream = resolveFor(video, quality, compatible, cancelled, showAccess);
                showAccess = Math.max(showAccess, wonIndex(video));
            } catch (Exception e) {
                Platform.runLater(() -> {
                    if (gen != showGen.get()) {
                        Diag.log("play", "Show " + video.id + ": pedido anterior descartado (outro vídeo foi pedido)");
                        return;
                    }
                    String msg = messageOf(e);
                    Diag.log("play", "Show " + video.id + ": falha ao resolver (tentativa " + attempt + "): " + msg);
                    if (isLinkRefused(msg) && canRetryOnline(video) && showAccess + 1 < accessStepCount()) {
                        // O YouTube recusou o link (403/410) ou pediu verificação: renova os
                        // cookies do navegador e, depois, tenta outro cliente do YouTube.
                        showRefused = true;
                        retryShowWithNextAccess(video, msg);
                        return;
                    }
                    if (isLinkRefused(msg) && canRetryOnline(video)) {
                        notePlanRefused(video, showAccess); // último plano da escada também conta contra a saúde
                    }
                    if (attempt == 0 && isFormatError(e) && canRetryOnline(video)) {
                        handleShowFailure(msg, MAX_ONLINE_ATTEMPTS - 1, false);
                        return;
                    }
                    // falha ao resolver o link não depende do modo de início (:start-time ou seek)
                    handleShowFailure(msg, showAttempt + 1, false);
                });
                return;
            }
            if (gen != showGen.get() || !showActive.get()) {
                return;
            }
            RelaySession relay = null;
            if (!stream.local()) {
                long openedAt = System.nanoTime();
                try {
                    relay = relay().open(stream, showRecovery(video, gen));
                } catch (RuntimeException e) {
                    String why = messageOf(e);
                    boolean circuit = e instanceof MediaRelay.CircuitOpenException;
                    Platform.runLater(() -> {
                        if (gen != showGen.get()) {
                            return;
                        }
                        Diag.log("play", "Show " + video.id + ": buffer local falhou: " + why);
                        if (circuit) {
                            // Servidor de vídeo em descanso (disjuntor aberto): falha
                            // rápida e a escada segue para outro formato/plano.
                            showCircuitOpen = true;
                            handleShowFailure(why);
                        } else {
                            handleShowFailure("Não foi possível abrir o buffer local do vídeo.");
                        }
                    });
                    return;
                }
                boolean ready = relay.awaitReady(RELAY_START_WAIT_MS);
                if (gen != showGen.get() || !showActive.get()) {
                    relay.closeAsync();
                    Diag.log("play", "Show " + video.id + ": pedido anterior descartado (outro vídeo foi pedido)");
                    return;
                }
                if (!ready && relay.error() != null) {
                    String why = relay.error();
                    relay.closeAsync();
                    Platform.runLater(() -> {
                        if (gen != showGen.get()) {
                            return;
                        }
                        Diag.log("play", "Show " + video.id + ": servidor de vídeo recusou: " + why);
                        boolean refused = isLinkRefused(why);
                        if (refused) {
                            showRefused = true;
                        }
                        if (refused && canRetryOnline(video) && showAccess + 1 < accessStepCount()) {
                            retryShowWithNextAccess(video, why);
                            return;
                        }
                        if (refused && canRetryOnline(video)) {
                            notePlanRefused(video, showAccess); // último plano da escada também conta contra a saúde
                        }
                        handleShowFailure("O servidor de vídeo recusou o link.");
                    });
                    return;
                }
                Diag.log("play", "Show " + video.id + (ready
                        ? ": primeiros bytes no buffer em " + (System.nanoTime() - openedAt) / 1_000_000 + " ms"
                        : ": primeiros bytes ainda chegando; o " + engineLabel() + " já vai abrir o relay")
                        + " (" + relay.describe() + ")");
            }
            awaitReleases();
            RelaySession finalRelay = relay;
            Platform.runLater(() -> {
                if (gen != showGen.get()) {
                    closeRelay(finalRelay);
                    return;
                }
                beginShowPlayback(gen, stream, finalRelay);
            });
        });
    }

    /**
     * O servidor de vídeo recusou o link (HTTP 403/410) ou o YouTube pediu
     * verificação: repete a resolução com o próximo plano de acesso
     * ({@link #accessPlans()}): primeiro os cookies do navegador renovados,
     * depois outro cliente do YouTube. Mantém o mesmo formato (tentativa) e o
     * ponto onde o show estava.
     */
    private void retryShowWithNextAccess(Video video, String why) {
        notePlanRefused(video, showAccess);
        showAccess++;
        String plan = nextPlanLabel(showAccess);
        long resumeAt = Math.max(showStartMillis, showTime.get());
        showStartMillis = resumeAt;
        showSeekStart = false;
        showFailureAttempt = -1;
        showFinishedHandled = false;
        resolver.invalidate(video.id);
        long gen = showGen.incrementAndGet();
        Diag.log("play", "Show " + video.id + ": tentativa " + showAttempt + " falhou — " + why
                + "; tentando de novo com " + plan);
        mediaTo(showMedia.get(), MediaState.RECOVERING, "tentativa " + showAttempt + " falhou — " + why
                + "; tentando de novo com " + plan);
        showLoading.set(true);
        showPlaying.set(false);
        showTime.set(resumeAt);
        showLength.set(0);
        showBuffered.set(0);
        showTotalBytes = 0;
        showTelemetry.set("");
        showBuffer.reset();
        showStatus.set("Tentando de novo com " + plan + "...");
        resetShowSessions();
        resolveShow(video, gen, showAttempt);
    }

    private void beginShowPlayback(long gen, ResolvedStream stream, RelaySession relay) {
        if (gen != showGen.get()) {
            closeRelay(relay);
            return;
        }
        showRefused = false;
        AppSettings s = settings.get();
        showStreamLocal = stream.local();
        showStreamFile = stream.local() && showVideo.get() != null && showVideo.get().isLocalFile();
        showStream = stream;
        closeRelay(showRelay);
        showRelay = relay;
        updateShowTelemetry(0, 0, 0);
        long total = relay != null ? relay.totalBytes() : stream.totalBytes();
        showTotalBytes = total;
        showBuffer.start(total);
        showBuffered.set(0);
        try {
            boolean sameMonitor = s.operatorScreen == s.showScreen;
            // false: o telão já está aberto; reafirmar a tela cheia aqui não pode
            // trazer a janela de volta para a frente se o operador está usando
            // o mesmo monitor e alternou para a janela do operador (Alt+Tab).
            showWindow.showOn(s.showScreen, s.showAlwaysOnTop, s.showHideCursor, sameMonitor, false);
            if (showSession == null) {
                showSession = newShowSession();
            }
            int volume = (int) Math.round(showVolume.get());
            PlaybackSource source = relay != null
                    ? PlaybackSource.online(relay.videoUrl(), relay.audioUrl(), total)
                    : PlaybackSource.local(stream.localFile());
            Diag.log("play", "Show " + (showVideo.get() == null ? "?" : showVideo.get().id) + ": tentativa " + showAttempt
                    + " (" + profileLabel(stream, relay) + ")"
                    + (showStartMillis > 0
                    ? ", a partir de " + showStartMillis + " ms" + (showSeekStart ? " (modo seek)" : "") : "")
                    + (frameMode ? ", modo quadro a quadro (decodificação única)" : ", modo tradicional (player + espelho)"));
            if (frameMode) {
                // Conta os quadros a partir daqui: o vigia usa isso para detectar
                // um player que "toca" mas não entrega imagem.
                liveFrames.clear();
                showFramesAtStart = liveFrames.frameCount();
                showPlayStarted = true;
            }
            PlaybackEngine session = showSession;
            showFade.set(0);
            showBuffering = false;
            boolean ok = session.play(source, volume, showStartMillis, showSeekStart);
            // O mudo é o que o operador deixou na aba "Ao vivo" (e fica salvo).
            session.setMute(showMuted.get());
            Diag.log("play", "Show " + (showVideo.get() == null ? "?" : showVideo.get().id) + ": " + engineLabel() + " "
                    + (ok ? "aceitou o stream" : "recusou o stream")
                    + " (volume " + volume + "%" + (showMuted.get() ? ", mudo" : "") + ")");
            if (!ok) {
                handleShowFailure("Não foi possível iniciar a reprodução na tela do show.");
                return;
            }
            mediaTo(showMedia.get(), MediaState.OPENING, "player aberto — tentativa " + showAttempt
                    + " (" + profileLabel(stream, relay) + ")");
            // No modo quadro a quadro a aba "Ao vivo" já mostra o mesmo quadro do
            // show: não existe espelho para abrir.
            if (mirrorVisible && !frameMode) {
                startMirror(stream);
            }
            showCircuitOpen = false; // o stream abriu: o servidor respondeu
            armShowWatchdog(gen, showAttempt, session);
            armQualityWatch(gen, showAttempt, session);
            armShowContentWatch(gen, showAttempt, session);
            // O show está tocando: o próximo item da fila já pode ser pré-carregado.
            prefetchNextItem(playlist.currentIndex());
        } catch (RuntimeException e) {
            failShow("Falha ao abrir a tela do show: " + e.getMessage());
        }
    }

    private void failShow(String message) {
        mediaTo(showMedia.get(), MediaState.FAILED, message == null ? "falha no show" : message);
        showGen.incrementAndGet();
        stopShowWatch();
        stopShowDeadline();
        stopShowContentWatch();
        Video failed = showVideo.get();
        showDeadlineAt = 0;
        showDeadlineHit = false;
        showFroze = false;
        showCircuitOpen = false;
        showAttempt = 0;
        showAccess = 0;
        showRefused = false;
        showFailureAttempt = -1;
        showActive.set(false);
        showLoading.set(false);
        showPlaying.set(false);
        showVideo.set(null);
        showTime.set(0);
        showLength.set(0);
        showBuffered.set(0);
        showFade.set(0);
        showTotalBytes = 0;
        showBuffer.reset();
        showStatus.set("Tela do show fechada");
        showStream = null;
        showTelemetry.set("");
        showQualityHeightProperty.set(0);
        qualityPrepGen++;
        stopFadeRunning = false;
        clearShowImages();
        releaseShowSessions();
        if (showWindow != null) {
            if (showWindow.isShowing()) {
                // Falha visível (Fase D): o telão continua na tela com o aviso do
                // que aconteceu, em vez de sumir (preto) sem explicação. O ESC
                // ou o "Encerrar show" fecham.
                showWindow.showFailure("Não foi possível tocar",
                        failed == null ? "" : failed.displayTitle(), message,
                        "Pressione ESC ou use “Encerrar show” na tela do operador para fechar.");
            } else {
                showWindow.hide();
            }
        }
        showStatus.set("Falha ao tocar: " + message);
        Diag.log("play", "Show encerrado com erro: " + message);
        onError.accept(message);
    }

    /**
     * O show não conseguiu tocar o stream (play() recusou, erro do VLC, relay
     * sem dados ou falha ao resolver): descarta players e relay e tenta a
     * próxima forma — perfil padrão (DASH), depois formato compatível (MP4 H.264
     * único). Se o show ia começar num ponto adiantado (veio da prévia) e o
     * {@code :start-time} não funcionou, repete a mesma tentativa em modo seek.
     * Esgotadas as tentativas, mostra o erro — o app nunca baixa o vídeo sozinho.
     */
    private void handleShowFailure(String message) {
        handleShowFailure(message, showAttempt + 1, true);
    }

    private void handleShowFailure(String message, int nextAttempt) {
        handleShowFailure(message, nextAttempt, true);
    }

    private void handleShowFailure(String message, int nextAttempt, boolean allowSeekRetry) {
        if (!showActive.get()) {
            return;
        }
        Video video = showVideo.get();
        if (video == null) {
            failShow(message);
            return;
        }
        if (showFailureAttempt == showAttempt) {
            return; // já tratado: o VLC pode emitir mais de um erro para a mesma tentativa
        }
        showFailureAttempt = showAttempt;
        stopShowWatch();
        if (showDeadlineHit) {
            // Prazo total de início esgotado: não tenta mais nada, mostra a falha.
            Diag.log("play", "Show " + video.id + ": prazo de início esgotado — desistindo");
            stopShowDeadline();
            stopShowContentWatch();
            failShow(showDeadlineMessage(video));
            return;
        }
        Diag.log("play", "Show " + video.id + ": tentativa " + showAttempt + " falhou — " + message);
        mediaTo(showMedia.get(), MediaState.RECOVERING, "tentativa " + showAttempt + " falhou — " + message);
        // A recusa do servidor de vídeo (HTTP 403/410) também chega pelo player: o
        // relay já tinha sido aberto e o erro do googlevideo veio depois da espera
        // pelos primeiros bytes (que é de 40 ms). Nesse caso o que resolve é a
        // escada de acesso — cookies renovados, outro cliente do YouTube —, e não
        // a troca de formato: o formato compatível do mesmo plano seria recusado
        // igual e só somaria mais uma volta inteira à espera.
        RelaySession failedRelay = showRelay;
        String relayWhy = failedRelay == null ? null : failedRelay.error();
        boolean refusedNow = refusedFailure(message, relayWhy);
        if (refusedNow && canRetryOnline(video)) {
            showRefused = true;
            String why = isLinkRefused(message) ? message : relayWhy;
            if (showAccess + 1 < accessStepCount()) {
                retryShowWithNextAccess(video, why);
                return;
            }
            notePlanRefused(video, showAccess); // último plano da escada também conta contra a saúde
            failShow(refusedFailureMessage(video));
            return;
        }
        if (frameStarved()) {
            fallbackFromFrameMode(video, message);
            return;
        }
        if (allowSeekRetry && showStartMillis > 0 && !showSeekStart && !showStreamLocal && canRetryOnline(video)) {
            retryShowInSeekMode(video, message);
            return;
        }
        if (showStreamLocal && showLocalRetries < 1) {
            // Arquivo no disco: o VLC às vezes reporta erro passageiro ao abrir.
            // Reabre uma vez com player novo antes de desistir.
            retryShowLocalFile(video, message);
            return;
        }
        if (nextAttempt < MAX_ONLINE_ATTEMPTS && canRetryOnline(video)) {
            // Troca de formato sem reiniciar do começo: se o stream caiu no meio,
            // o próximo formato continua do ponto onde o show estava.
            long resumeAt = Math.max(showStartMillis, showTime.get());
            if (resumeAt != showStartMillis) {
                Diag.log("play", "Show " + video.id + ": trocando de formato e retomando de " + resumeAt + " ms"
                        + " (em vez de " + showStartMillis + " ms)");
            }
            showStartMillis = resumeAt;
            showAttempt = nextAttempt;
            showSeekStart = false;
            showFailureAttempt = -1;
            showFinishedHandled = false;
            resolver.invalidate(video.id);
            long gen = showGen.incrementAndGet();
            showLoading.set(true);
            showPlaying.set(false);
            showTime.set(resumeAt);
            showLength.set(0);
            showBuffered.set(0);
            showTotalBytes = 0;
            showBuffer.reset();
            showStatus.set("Tentando outro formato de vídeo...");
            resetShowSessions();
            resolveShow(video, gen, nextAttempt);
            return;
        }
        if (canRetryOnline(video)) {
            failShow(showRefused ? refusedFailureMessage(video)
                    : showFroze ? frozenFailureMessage(video)
                    : showCircuitOpen ? circuitFailureMessage(video)
                    : onlineFailureMessage(video));
            return;
        }
        failShow(message);
    }

    /** Apaga a imagem exibida no show e na aba "Ao vivo" (nos dois modos). */
    private void clearShowImages() {
        liveFrames.clear();
        showFrames.clear();
        mirrorFrames.clear();
        if (showWindow != null) {
            showWindow.clearFailure();
            if (showWindow.imageView() != null) {
                showWindow.imageView().setImage(null);
            }
        }
        if (showMirrorImageView != null) {
            showMirrorImageView.setImage(null);
        }
    }

    /**
     * O player do show está tocando (ou já avançou o tempo) mas o VLC não
     * entregou nenhum quadro ao sink desde o início desta tentativa: o modo
     * quadro a quadro não funciona nesta máquina/vídeo.
     */
    private boolean frameStarved() {
        if (!frameMode || !showPlayStarted || liveFrames.frameCount() != showFramesAtStart) {
            return false;
        }
        PlaybackEngine session = showSession;
        return showTime.get() >= STARTED_MS || (session != null && session.isPlaying());
    }

    /**
     * O modo quadro a quadro não entregou quadros: repete a MESMA tentativa com o
     * player tradicional (ImageView do VLCJ) e o espelho como reserva. O modo
     * quadro a quadro fica desligado pelo resto desta execução; na próxima vez
     * que o app abrir ele é tentado de novo.
     */
    private void fallbackFromFrameMode(Video video, String reason) {
        // Se o modo quadro a quadro já estava tocando há alguns segundos, o
        // player tradicional continua do ponto onde o show estava (sem repetir
        // o começo).
        long resumeAt = Math.max(showStartMillis, showTime.get());
        if (resumeAt != showStartMillis) {
            Diag.log("play", "Show " + video.id + ": modo tradicional vai retomar de " + resumeAt + " ms");
            showStartMillis = resumeAt;
        }
        Diag.log("play", "Show " + video.id + ": o modo quadro a quadro não entregou quadros (" + reason
                + ") — repetindo a tentativa " + showAttempt + " com o player tradicional");
        mediaTo(showMedia.get(), MediaState.RECOVERING,
                "modo quadro a quadro não entregou quadros — repetindo com o player tradicional");
        frameFallback = true;
        frameMode = false;
        clearShowImages();
        showFailureAttempt = -1;
        showFinishedHandled = false;
        long gen = showGen.incrementAndGet();
        showLoading.set(true);
        showPlaying.set(false);
        showTime.set(showStartMillis);
        showLength.set(0);
        showBuffered.set(0);
        showTotalBytes = 0;
        showBuffer.reset();
        showStatus.set("Tentando outro modo de exibição...");
        resetShowSessions();
        resolveShow(video, gen, showAttempt);
    }

    /**
     * Repete a MESMA tentativa (mesmo perfil de formato) em modo seek: a mídia
     * abre do início e vai para {@link #showStartMillis} assim que o vídeo
     * realmente começa. O VLC às vezes encerra ou não inicia um stream DASH
     * (vídeo + áudio slave) aberto com {@code :start-time}; nesse modo o ponto
     * inicial é atingido por seek, sem a opção.
     */
    private void retryShowInSeekMode(Video video, String reason) {
        Diag.log("play", "Show " + video.id + ": tentativa " + showAttempt
                + " repetida em modo seek (sem :start-time) — " + reason);
        mediaTo(showMedia.get(), MediaState.RECOVERING, "repetindo a tentativa em modo seek — " + reason);
        showSeekStart = true;
        showFailureAttempt = -1;
        showFinishedHandled = false;
        long gen = showGen.incrementAndGet();
        showLoading.set(true);
        showPlaying.set(false);
        showTime.set(showStartMillis);
        showLength.set(0);
        showBuffered.set(0);
        showTotalBytes = 0;
        showBuffer.reset();
        showStatus.set("Iniciando do ponto da prévia...");
        resetShowSessions();
        resolveShow(video, gen, showAttempt);
    }

    /** Reabre o arquivo local do show com um player novo (mesma tentativa). */
    private void retryShowLocalFile(Video video, String reason) {
        Diag.log("play", "Show " + video.id + ": reabrindo o arquivo local com um player novo — " + reason);
        mediaTo(showMedia.get(), MediaState.RECOVERING,
                "arquivo local falhou — reabrindo com um player novo (" + reason + ")");
        showLocalRetries++;
        showFailureAttempt = -1;
        showFinishedHandled = false;
        long gen = showGen.incrementAndGet();
        showLoading.set(true);
        showPlaying.set(false);
        showTime.set(showStartMillis);
        showLength.set(0);
        showBuffered.set(0);
        showTotalBytes = 0;
        showBuffer.reset();
        showStatus.set("Reabrindo o arquivo...");
        resetShowSessions();
        resolveShow(video, gen, showAttempt);
    }

    /** Título entre aspas do vídeo para as mensagens de falha ("o vídeo" quando não há). */
    private static String videoTitle(Video video) {
        return video == null || video.displayTitle() == null || video.displayTitle().isBlank()
                ? "o vídeo" : "“" + video.displayTitle() + "”";
    }

    // ------------------------------------------------- Fase E: sessão de mídia (máquina de estados)

    /** Sessão de mídia da prévia (a última aberta; null antes do primeiro pedido). */
    public MediaSession previewMediaSession() {
        return previewMedia.get();
    }

    /** Sessão de mídia do show (a última aberta; null antes do primeiro pedido). */
    public MediaSession showMediaSession() {
        return showMedia.get();
    }

    /** Abre uma sessão de mídia nova ("s1", "s2"…) e registra no log estruturado. */
    private MediaSession openMediaSession(String screen, Video video) {
        MediaSession session = MediaSession.begin("s" + mediaSessionSeq.incrementAndGet(), screen,
                video == null || video.id == null ? "" : video.id,
                video == null || video.displayTitle() == null ? "" : video.displayTitle(),
                System::currentTimeMillis, this::mediaSessionChanged);
        Diag.event("sessao", "aberta", "sessao", session.id(), "tela", screen,
                "video", session.videoId(), "titulo", session.title());
        return session;
    }

    /** Cada transição da sessão vira uma linha no log estruturado (eventos.jsonl) e no palco.log. */
    private void mediaSessionChanged(MediaSession session, MediaSession.Change change) {
        Diag.event("sessao", change.expected() ? "mudou" : "mudou_inesperado",
                "sessao", session.id(), "tela", session.screen(), "video", session.videoId(),
                "de", change.from().name(), "para", change.to().name(), "motivo", change.reason(),
                "ms", change.atMs() - session.startedAtMs());
    }

    /** Leva a sessão a um estado (null-safe; o mesmo estado não faz nada). */
    private static void mediaTo(MediaSession session, MediaState state, String reason) {
        if (session != null) {
            session.to(state, reason);
        }
    }

    /** Encerra a sessão se ela ainda está em andamento (não mexe em FAILED/ENDED). */
    private static void mediaEnd(MediaSession session, String reason) {
        if (session != null && session.isActive()) {
            session.to(MediaState.ENDED, reason);
        }
    }

    /**
     * Texto das sessões de mídia (atual e histórico de transições) para o
     * diagnóstico exportado pela Administração.
     */
    public List<String> diagnosticLines() {
        List<String> lines = new ArrayList<>();
        MediaSession preview = previewMedia.get();
        MediaSession show = showMedia.get();
        lines.add("Sessão da prévia: " + (preview == null ? "(nenhuma)" : preview.summary()));
        lines.add("Sessão do show: " + (show == null ? "(nenhuma)" : show.summary()));
        lines.add("Histórico de sessões de mídia:");
        if (preview == null && show == null) {
            lines.add("  (nenhuma sessão aberta ainda)");
        }
        if (preview != null) {
            lines.add(preview.historyText());
        }
        if (show != null && show != preview) {
            lines.add(show.historyText());
        }
        return lines;
    }

    /** Prazo total de início esgotado na prévia (Fase D). */
    private static String previewDeadlineMessage(Video video) {
        return "A prévia de " + videoTitle(video) + " não começou a tocar em "
                + StartDeadline.describe(START_TOTAL_DEADLINE_MS) + ". Tente de novo ou baixe o vídeo pela Fila.";
    }

    /** Prazo total de início esgotado no show (Fase D). */
    private static String showDeadlineMessage(Video video) {
        return "O vídeo " + videoTitle(video) + " não começou a tocar em "
                + StartDeadline.describe(START_TOTAL_DEADLINE_MS)
                + ". Tente de novo ou baixe o vídeo pela Fila para tocar do arquivo baixado.";
    }

    /** O vídeo congelou no meio e não voltou a tocar na prévia (Fase D). */
    private static String frozenPreviewMessage(Video video) {
        return "A prévia de " + videoTitle(video) + " travou no meio e não voltou a tocar. "
                + "Tente de novo ou baixe o vídeo pela Fila.";
    }

    /** O vídeo congelou no meio e não voltou a tocar no show (Fase D). */
    private static String frozenFailureMessage(Video video) {
        return "O vídeo " + videoTitle(video) + " travou no meio e não voltou a tocar. "
                + "Tente de novo ou baixe o vídeo pela Fila para tocar do arquivo baixado.";
    }

    /** O servidor de vídeo está em descanso (disjuntor aberto) — show (Fase D). */
    private static String circuitFailureMessage(Video video) {
        return "Não foi possível tocar " + videoTitle(video) + ": o servidor de vídeo falhou várias vezes seguidas "
                + "e ficou em descanso por alguns instantes. Tente de novo em instantes ou baixe o vídeo pela Fila.";
    }

    /** O servidor de vídeo está em descanso (disjuntor aberto) — prévia (Fase D). */
    private static String circuitPreviewMessage(Video video) {
        return "A prévia de " + videoTitle(video) + " não tocou: o servidor de vídeo falhou várias vezes seguidas "
                + "e ficou em descanso por alguns instantes. Tente de novo em instantes ou baixe o vídeo pela Fila.";
    }

    /** Mensagem para o operador quando o vídeo não toca online (nunca baixamos sozinhos). */
    private static String onlineFailureMessage(Video video) {
        String title = video == null || video.displayTitle() == null || video.displayTitle().isBlank()
                ? "o vídeo" : "“" + video.displayTitle() + "”";
        return "Não foi possível tocar " + title + " online. Verifique a conexão ou baixe o vídeo pela Fila "
                + "para tocar do arquivo baixado.";
    }

    /** Vídeo online que ainda não está baixado: vale tentar outra forma de transmissão. */
    private boolean canRetryOnline(Video video) {
        return video != null && !video.isLocalFile()
                && (downloadStore == null || !downloadStore.isDownloaded(video.id));
    }

    private static String profileLabel(ResolvedStream stream, RelaySession relay) {
        if (stream.local()) {
            return "arquivo local";
        }
        String kind = stream.audioUrl() != null && !stream.audioUrl().isBlank() ? "vídeo+áudio (DASH)" : "arquivo único";
        String origin = Diag.shortUrl(stream.mediaUrl());
        return "relay local, " + kind + " ← " + origin + (relay == null ? "" : " [" + relay.describe() + "]");
    }

    /** Erro do yt-dlp por não existir formato com o seletor pedido. */
    private static boolean isFormatError(Throwable e) {
        String msg = e.getMessage() == null ? "" : e.getMessage().toLowerCase(Locale.ROOT);
        return msg.contains("requested format is not available") || msg.contains("no video formats found")
                || msg.contains("formato");
    }

    /**
     * Planos de acesso tentados, nesta ordem, quando o servidor de vídeo recusa
     * o link (HTTP 403/410) — além do acesso padrão (passo 0):
     * <ol>
     *   <li>renovar os cookies do navegador (arquivo automático do Palco) e resolver de novo;</li>
     *   <li>outro cliente do YouTube: o conjunto padrão sem o cliente de TV
     *       ({@code default,-tv_samsung}), que é o mais recusado pelo googlevideo;</li>
     *   <li>cliente de navegador ({@code web_safari});</li>
     *   <li>cliente móvel ({@code mweb}).</li>
     * </ol>
     */
    static List<AccessPlan> accessPlans() {
        return SourceBroker.canonicalPlans();
    }

    /** Plano do passo de acesso informado (0 = padrão; acima do total = o último). */
    static AccessPlan accessPlan(int access) {
        List<AccessPlan> plans = accessPlans();
        if (access <= 0) {
            return AccessPlan.STANDARD;
        }
        return plans.get(Math.min(access, plans.size()) - 1);
    }

    /** Quantos passos de acesso existem no total (o padrão + os alternativos). */
    static int accessSteps() {
        return accessPlans().size() + 1;
    }

    /**
     * A falha conta como recusa do servidor de vídeo (HTTP 403/410)? Olha o
     * texto do erro do player e o erro guardado no relay: na internet real a
     * recusa quase sempre chega pelo player, depois da espera curta pelos
     * primeiros bytes, e antes isso levava à troca de formato em vez da escada
     * de acesso (cookies renovados, outro cliente do YouTube).
     */
    static boolean refusedFailure(String message, String relayError) {
        return isLinkRefused(message) || (relayError != null && isLinkRefused(relayError));
    }

    /**
     * O prazo total de início vale para o início inteiro, inclusive as
     * retentativas: só dispara se ainda é o mesmo pedido (token), com o show
     * ativo e ainda carregando. Cada retentativa incrementa showGen — a
     * comparação por gen desarmava o prazo na primeira e a escada podia passar
     * de 50 s.
     */
    static boolean deadlineApplies(long token, long currentToken, boolean active, boolean loading) {
        return token == currentToken && active && loading;
    }

    /**
     * O texto indica que o servidor de vídeo recusou o link (HTTP 403/410) ou
     * que o YouTube pediu verificação anti-bot? Nesses casos vale repetir a
     * resolução com cookies renovados e outro cliente do YouTube.
     */
    static boolean isLinkRefused(String text) {
        return SourceBroker.isRefused(text);
    }

    /** Plano do passo de acesso informado: usa a escada do broker (plano grudado primeiro) quando há um. */
    private AccessPlan planFor(int access) {
        return broker != null ? broker.planAt(access) : accessPlan(access);
    }

    /** Quantos passos de acesso existem no total (com broker: a escada dele; sem: a canônica). */
    private int accessStepCount() {
        return broker != null ? broker.steps() : accessSteps();
    }

    /**
     * Plano que de fato produziu o link deste passo: o que o broker usou na
     * última resolução deste vídeo. Com o hedge quem resolve é o primeiro plano
     * saudável da ordem, e o índice da escada pode não ser o dele (o plano
     * grudado muda a escada) — marcar pelo índice recusava o plano errado, o
     * plano grudado continuava na frente e era resolvido de novo, recusado de
     * novo, até a escada acabar. Sem broker, é o plano do passo.
     */
    private AccessPlan usedPlan(Video video, int access) {
        if (broker != null && video != null) {
            AccessPlan won = broker.lastWonPlan(video.id);
            if (won != null) {
                return won;
            }
        }
        return planFor(access);
    }

    /**
     * Nome do plano que o próximo passo vai tentar: com o broker, o primeiro da
     * ordem de tentativa agora (o hedge começa por ele; o plano recusado já foi
     * para o fim); sem broker, o plano do passo.
     */
    private String nextPlanLabel(int access) {
        if (broker != null) {
            return SourceBroker.labelOf(broker.planOrder().get(0));
        }
        return planFor(access).label();
    }

    /** O servidor de vídeo recusou o link do plano usado neste passo: conta contra a saúde dele. */
    private void notePlanRefused(Video video, int access) {
        if (broker != null) {
            broker.noteRefused(usedPlan(video, access));
        }
    }

    /** O vídeo começou a tocar com o plano usado neste passo: se não é o padrão, ele vira o plano preferido. */
    private void notePlanPlayed(Video video, int access) {
        if (broker != null) {
            broker.noteWorked(usedPlan(video, access));
        }
    }

    /** Índice, na escada, do plano que resolveu o vídeo por último (0 quando não há broker). */
    private int wonIndex(Video video) {
        return broker == null || video == null ? 0 : Math.max(0, broker.lastWinIndex(video.id, 0));
    }

    /**
     * Resolve o vídeo pelo passo de acesso informado. No passo 0, com broker, usa
     * o hedge (o plano preferido começa na hora e o próximo entra em paralelo se
     * demorar); nos demais passos tenta só o plano daquele passo da escada.
     */
    private ResolvedStream resolveFor(Video video, int quality, boolean compatible,
                                      java.util.function.BooleanSupplier cancelled, int access) {
        if (broker != null) {
            // Com o broker, TODO passo de acesso passa pelo hedge: o plano que
            // recusou o link já foi marcado (notePlanRefused) e vai para o fim da
            // ordem, e os planos saudáveis entram em paralelo (um a cada 1,2 s),
            // valendo o primeiro que resolver. Antes, a partir do passo 1, cada
            // plano era tentado sozinho e em série — cookies renovados + três
            // clientes, cada um com o caminho rápido e o completo —, e essa
            // escada somava dezenas de segundos até o vídeo começar.
            return broker.resolveBest(video, quality, compatible, cancelled);
        }
        AccessPlan plan = planFor(access);
        return compatible ? resolver.resolveCompatible(video, cancelled, plan)
                : resolver.resolveQuality(video, quality, cancelled, plan);
    }

    /** Mensagem final do show quando o YouTube recusou todos os links tentados. */
    static String refusedFailureMessage(Video video) {
        String title = video == null || video.displayTitle() == null || video.displayTitle().isBlank()
                ? "o vídeo" : "“" + video.displayTitle() + "”";
        return "O YouTube recusou o link de " + title + " (HTTP 403), mesmo depois de tentar com os cookies do "
                + "navegador e com outros clientes. Baixe o vídeo pela Fila para tocar do arquivo baixado.";
    }

    /** Mensagem final da prévia quando o YouTube recusou todos os links tentados. */
    static String refusedPreviewMessage(Video video) {
        String title = video == null || video.displayTitle() == null || video.displayTitle().isBlank()
                ? "o vídeo" : "“" + video.displayTitle() + "”";
        return "O YouTube recusou o link de " + title + " (HTTP 403) na prévia, mesmo depois de tentar com os cookies "
                + "do navegador e com outros clientes. Baixe o vídeo pela Fila para tocar do arquivo baixado.";
    }

    private void handleShowFinished() {
        if (!showActive.get() || showFinishedHandled) {
            return;
        }
        showFinishedHandled = true;
        stopShowContentWatch();
        Video ended = showVideo.get();
        long at = showTime.get();
        long length = showLength.get();
        Diag.log("play", "Show " + (ended == null ? "?" : ended.id) + ": fim da mídia em " + at
                + " ms (duração " + length + " ms)");
        // O VLC às vezes desiste de um stream que caiu (servidor recusou um
        // trecho, a rede oscilou) e avisa "fim" muito antes do fim real do
        // vídeo. Isso não é o fim do vídeo: tenta outro formato em vez de
        // encerrar o show no meio.
        if (ended != null && !showStreamLocal && length > 0 && at >= 0 && at < length - EARLY_END_MARGIN_MS
                && canRetryOnline(ended)) {
            Diag.log("play", "Show " + ended.id + ": fim prematuro (" + at + " ms de " + length + " ms) — retomando");
            showFinishedHandled = false;
            handleShowFailure("O stream caiu antes do fim do vídeo.");
            return;
        }
        AppSettings s = settings.get();
        int index = playlist.currentIndex();
        if (s.autoAdvance && index >= 0 && index + 1 < playlist.items().size()) {
            mediaEnd(showMedia.get(), "fim do vídeo");
            startShowAt(index + 1);
            return;
        }
        if (s.showCloseAtQueueEnd) {
            mediaEnd(showMedia.get(), "fim do vídeo — sequência concluída");
            showStop();
            showStatus.set("Sequência concluída");
        } else {
            mediaEnd(showMedia.get(), "fim do vídeo");
            showPlaying.set(false);
            showLoading.set(false);
            dispose(mirrorSession);
            mirrorSession = null;
            closeRelay(mirrorRelay);
            mirrorRelay = null;
            // O vídeo terminou: o relay do show já baixou tudo o que precisava.
            closeRelay(showRelay);
            showRelay = null;
            clearShowImages();
            showStatus.set("Fim da sequência");
        }
    }

    public void showTogglePlay() {
        if (!ensureEngine()) {
            return;
        }
        if (!showActive.get()) {
            int index = playlist.currentIndex();
            if (index < 0 && !playlist.items().isEmpty()) {
                index = 0;
            }
            if (index >= 0) {
                startShowAt(index);
            } else {
                onInfo.accept("A fila está vazia. Adicione um vídeo para tocar na tela do show.");
            }
            return;
        }
        if (showLoading.get()) {
            return;
        }
        if (showSession != null) {
            showSession.togglePause();
        }
        if (mirrorSession != null) {
            mirrorSession.togglePause();
        }
    }

    public void showNext() {
        if (!ensureEngine()) {
            return;
        }
        if (playlist.items().isEmpty()) {
            onInfo.accept("A fila está vazia.");
            return;
        }
        if (!showActive.get()) {
            startShowAt(Math.min(Math.max(0, playlist.currentIndex() + 1), playlist.items().size() - 1));
            return;
        }
        int index = playlist.currentIndex();
        if (index + 1 < playlist.items().size()) {
            startShowAt(index + 1);
        } else {
            onInfo.accept("Este já é o último vídeo da fila.");
        }
    }

    public void showPrevious() {
        if (!ensureEngine()) {
            return;
        }
        if (playlist.items().isEmpty()) {
            onInfo.accept("A fila está vazia.");
            return;
        }
        if (!showActive.get()) {
            startShowAt(Math.max(0, playlist.currentIndex()));
            return;
        }
        if (showTime.get() > 5000) {
            showSeek(0);
            return;
        }
        int index = playlist.currentIndex();
        if (index > 0) {
            startShowAt(index - 1);
        } else {
            showSeek(0);
        }
    }

    /**
     * Botão "Encerrar show". Com o vídeo no ar, o som e a imagem caem num
     * fade-out curto antes de fechar o telão (sem corte seco); parado ou
     * carregando, fecha na hora.
     */
    public void showStop() {
        if (stopFadeRunning) {
            return;
        }
        PlaybackEngine session = showSession;
        long fadeMs = stopFadeMillis();
        boolean onAir = fadeMs > 0 && session != null && showActive.get() && !showLoading.get()
                && (showPlaying.get() || session.isPaused()) && showFade.get() < 0.98;
        if (onAir) {
            stopFadeRunning = true;
            Diag.log("play", "Encerrar show: fade-out de " + fadeMs + " ms");
            session.fadeOutVolume(fadeMs);
            Timeline fade = new Timeline(new KeyFrame(Duration.millis(fadeMs),
                    new KeyValue(showFade, 1.0, Interpolator.EASE_IN)));
            fade.setOnFinished(event -> {
                stopFadeRunning = false;
                stopShowNow();
            });
            fade.play();
            return;
        }
        stopShowNow();
    }

    /** Duração do fade ao "Encerrar show" (Administração); 0 fecha na hora. */
    private long stopFadeMillis() {
        AppSettings s = settings.get();
        return s == null ? STOP_FADE_MS : Math.max(0L, Math.min(5_000L, s.showStopFadeMs));
    }

    private void stopShowNow() {
        stopFadeRunning = false;
        disarmCue("show encerrado");
        Video stopped = showVideo.get();
        Diag.log("play", "Show encerrado" + (stopped == null ? "" : " (" + stopped.id + ")"));
        mediaEnd(showMedia.get(), "show encerrado pelo operador");
        showGen.incrementAndGet();
        stopShowWatch();
        stopQualityWatch();
        stopShowDeadline();
        stopShowContentWatch();
        showDeadlineAt = 0;
        showDeadlineHit = false;
        showFroze = false;
        showCircuitOpen = false;
        showFreezeReopens = 0;
        showAttempt = 0;
        showFailureAttempt = -1;
        // Solta os players do show e do espelho antes de esconder a janela; o
        // próximo show (fila, busca ou baixado) começa com players novos.
        releaseShowSessions();
        if (showWindow != null) {
            showWindow.hide();
        }
        showActive.set(false);
        showLoading.set(false);
        showPlaying.set(false);
        showVideo.set(null);
        showTime.set(0);
        showLength.set(0);
        showBuffered.set(0);
        showFade.set(0);
        showTotalBytes = 0;
        showBuffer.reset();
        showStatus.set("Tela do show fechada");
        showStream = null;
        showTelemetry.set("");
        showQualityHeightProperty.set(0);
        qualityPrepGen++;
        clearShowImages();
        // Show encerrado: o player já pode ser armado com o próximo mais provável.
        armCueForCandidate();
    }

    public void showSeek(long millis) {
        if (!engineAvailable || !showActive.get() || showLoading.get() || showSession == null) {
            return;
        }
        long length = showLength.get();
        long target = Math.max(0, millis);
        if (length > 0) {
            target = Math.min(target, length);
        }
        long readNow = showSeekBase(target);
        showSession.seek(target);
        if (mirrorSession != null) {
            mirrorSession.seek(target);
        }
        showBuffer.onSeek(target, readNow);
        showBuffered.set(Math.max(target, showBuffered.get()));
        showTime.set(target);
    }

    /** Base (em bytes) da barra de buffer do show depois de um seek. */
    private long showSeekBase(long target) {
        RelaySession relay = showRelay;
        if (relay != null) {
            return relay.offsetForTime(target, showLength.get());
        }
        return showSession == null ? -1 : showSession.readBytes();
    }

    public void showSetVolume(double volume) {
        double clamped = Math.max(0, Math.min(100, volume));
        boolean mudou = Math.abs(clamped - showVolume.get()) >= 0.5;
        showVolume.set(clamped);
        if (showSession != null) {
            showSession.setVolume((int) Math.round(clamped));
        }
        if (mudou) {
            Diag.log("play", "Volume do show: " + Math.round(clamped) + "%");
        }
        persistVolumesSoon();
    }

    public void showToggleMute() {
        boolean muted = !showMuted.get();
        showMuted.set(muted);
        if (showSession != null) {
            showSession.setMute(muted);
        }
        Diag.log("play", "Show: " + (muted ? "mudo ligado" : "mudo desligado")
                + " (volume " + Math.round(showVolume.get()) + "%)");
        persistVolumesSoon();
    }

    /**
     * Guarda o volume/mudo do show e o volume da prévia no arquivo de
     * configurações, com um pequeno atraso: arrastar o controle deslizante
     * dispara dezenas de eventos e só o último valor interessa. Assim o próximo
     * vídeo (e a próxima abertura do app) já começam com o som que o operador
     * deixou.
     */
    private void persistVolumesSoon() {
        long seq = volumeSaveSeq.incrementAndGet();
        Thread.ofVirtual().name("palco-salvar-volume").start(() -> {
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            if (volumeSaveSeq.get() != seq) {
                return;
            }
            persistVolumesNow();
        });
    }

    /** Grava agora o volume/mudo do show e o volume da prévia (se mudaram). */
    public synchronized void persistVolumesNow() {
        AppSettings current = settings.get();
        if (current == null || settingsStore == null) {
            return;
        }
        int show = (int) Math.round(showVolume.get());
        boolean muted = showMuted.get();
        int preview = previewVolume;
        if (current.showVolume == show && current.showMuted == muted && current.previewVolume == preview) {
            return;
        }
        AppSettings updated = current.copy();
        updated.showVolume = show;
        updated.showMuted = muted;
        updated.previewVolume = preview;
        updated.validate();
        settingsStore.replace(updated);
    }

    public boolean showMuted() {
        return showMuted.get();
    }

    public void applySettings() {
        AppSettings s = settings.get();
        FadeOut.setDefaultMillis(s.fadeOutMs);
        cache.setMaxBytes(Math.max(0, s.cacheMaxMb) * br.com.palco.cache.MediaCache.MB);
        if (s.cultoMode != cultoMode) {
            setCultoMode(s.cultoMode);
        }
        if (showWindow != null) {
            showWindow.setAlwaysOnTop(s.showAlwaysOnTop);
            showWindow.setSameScreenAsOperator(s.operatorScreen == s.showScreen);
            showWindow.setHideCursor(s.showHideCursor);
            applyShowIdleImage(s);
        }
        if (!showActive.get()) {
            showVolume.set(s.showVolume);
            showMuted.set(s.showMuted);
            previewVolume = s.previewVolume;
            // Com o show parado, a próxima reprodução já segue a opção escolhida.
            boolean wanted = s.showMirrorFrameExact && !frameFallback;
            if (wanted != frameMode) {
                frameMode = wanted;
                // Cada modo tem o seu player (sink): descarta o antigo para o
                // próximo show já nascer no modo escolhido.
                releaseShowSessions();
            }
        }
    }

    /**
     * Imagem de espera da tela do show (Administração → Tela do show): aparece
     * no telão enquanto o vídeo carrega. Vazio = tela preta (padrão). O arquivo
     * só é lido de novo quando o caminho muda.
     */
    private void applyShowIdleImage(AppSettings s) {
        if (showWindow == null) {
            return;
        }
        String path = s.showIdleImage == null ? "" : s.showIdleImage.trim();
        if (path.equals(idleImagePath)) {
            return;
        }
        idleImagePath = path;
        showWindow.setIdleImage(ShowIdleImage.load(path));
        if (path.isEmpty()) {
            Diag.log("play", "Imagem de espera do show: tela preta (padrão)");
        } else if (ShowIdleImage.fileOf(path) != null) {
            Diag.log("play", "Imagem de espera do show: " + path);
        }
    }

    /**
     * A tela "Ao vivo" é a única que mostra o espelho do show. Fora dela o
     * espelho não toca: decodificar o mesmo vídeo duas vezes (show + espelho) e
     * baixar dois streams pesava à toa na CPU, na rede e na memória — e
     * ajudava o vídeo a "travar" em computadores mais simples.
     *
     * <p>No modo quadro a quadro (padrão) não existe espelho nenhum: a aba "Ao
     * vivo" mostra a mesma imagem do show, então aqui só se anota que ela está
     * visível.</p>
     */
    public void setMirrorVisible(boolean visible) {
        if (mirrorVisible == visible) {
            return;
        }
        mirrorVisible = visible;
        if (frameMode) {
            return;
        }
        if (!visible) {
            dispose(mirrorSession);
            mirrorSession = null;
            closeRelay(mirrorRelay);
            mirrorRelay = null;
            return;
        }
        if (showActive.get() && showStream != null) {
            // O espelho é um player novo: espera as liberações em andamento fora
            // da thread da interface antes de criá-lo.
            long gen = showGen.get();
            executor.submit(() -> {
                awaitReleases();
                Platform.runLater(() -> {
                    if (mirrorVisible && showActive.get() && gen == showGen.get() && showStream != null) {
                        startMirror(showStream);
                    }
                });
            });
        }
    }

    /**
     * Abre o espelho da tela "Ao vivo". Ele tem o seu próprio player e o seu
     * próprio relay (conexão separada, como antes): assim um seek no telão não
     * mexe no que o operador está vendo e vice-versa.
     */
    private void startMirror(ResolvedStream stream) {
        if (!mirrorVisible) {
            return;
        }
        try {
            if (mirrorSession == null) {
                mirrorSession = newMirrorSession();
            }
            mirrorSession.setMute(true);
            // O espelho entra já no ponto em que o telão está (não no 0:00),
            // para o operador ver exatamente o mesmo quadro da tela do show.
            long at = Math.max(0, showTime.get());
            mirrorLastSeekAt = System.currentTimeMillis();
            PlaybackSource source;
            RelaySession relay = null;
            if (stream.local()) {
                source = PlaybackSource.local(stream.localFile());
            } else {
                Video mirrored = showVideo.get();
                relay = relay().open(stream, mirrored == null ? null : showRecovery(mirrored, showGen.get()));
                closeRelay(mirrorRelay);
                mirrorRelay = relay;
                source = PlaybackSource.online(relay.videoUrl(), relay.audioUrl(), relay.totalBytes());
            }
            mirrorSession.play(source, 0, at);
            Diag.log("play", "Espelho (tela Ao vivo): " + profileLabel(stream, relay) + " a partir de " + at + " ms");
        } catch (RuntimeException ignored) {
            // o espelho é apenas uma conveniência visual; o show segue normalmente
        }
    }

    private void stopMirror() {
        if (mirrorSession != null) {
            mirrorSession.stopAsync();
        }
    }

    /**
     * Mantém o espelho ("Ao vivo") alinhado ao telão: acompanha a pausa e, se a
     * diferença passar de {@link #MIRROR_SYNC_TOLERANCE_MS}, reposiciona o
     * espelho no ponto exato do show.
     */
    private void syncMirror(long mirrorTime) {
        if (!showActive.get() || showLoading.get() || mirrorSession == null) {
            return;
        }
        if (!showPlaying.get()) {
            if (mirrorSession.isPlaying()) {
                mirrorSession.pause();
            }
            return;
        }
        long target = showTime.get();
        if (target <= 0 || Math.abs(mirrorTime - target) <= MIRROR_SYNC_TOLERANCE_MS) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - mirrorLastSeekAt < MIRROR_SYNC_COOLDOWN_MS) {
            return;
        }
        mirrorLastSeekAt = now;
        mirrorSession.seek(target);
    }

    private boolean ensureEngine() {
        if (engineAvailable) {
            return true;
        }
        onError.accept(engineError == null || engineError.isBlank()
                ? "Player de vídeo indisponível. Instale o libmpv (mpv) ou o VLC 3.0 ou superior."
                : engineError);
        return false;
    }

    private static String messageOf(Throwable e) {
        String msg = e.getMessage();
        if (msg == null || msg.isBlank()) {
            return "Falha inesperada ao preparar o vídeo.";
        }
        return msg;
    }

    public void shutdown() {
        prepClosed = true;
        prepQueue.clear();
        synchronized (prepLock) {
            prepLock.notifyAll();
            if (prepWorker != null) {
                prepWorker.interrupt();
            }
        }
        disarmCue("app fechando");
        queuePrefetchExecutor.shutdownNow();
        persistVolumesNow();
        previewGen.incrementAndGet();
        showGen.incrementAndGet();
        stopPreviewWatch();
        stopShowWatch();
        stopQualityWatch();
        List<Thread> releases = new ArrayList<>();
        addRelease(releases, previewSession);
        addRelease(releases, showSession);
        addRelease(releases, mirrorSession);
        addRelease(releases, cueSession);
        cueSession = null;
        previewSession = null;
        showSession = null;
        mirrorSession = null;
        closeRelay(previewRelay);
        closeRelay(showRelay);
        closeRelay(mirrorRelay);
        previewRelay = null;
        showRelay = null;
        mirrorRelay = null;
        if (showWindow != null) {
            showWindow.close();
        }
        // A liberação dos players roda em segundo plano; espera no máximo 3 s
        // (um stream de rede travado não pode impedir o app de fechar).
        long deadline = System.nanoTime() + 3_000_000_000L;
        for (Thread t : releases) {
            long leftMs = (deadline - System.nanoTime()) / 1_000_000L;
            if (leftMs <= 0) {
                break;
            }
            try {
                t.join(leftMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        if (vlcEngine != null) {
            vlcEngine.close();
        }
        MediaRelay relay = mediaRelay;
        mediaRelay = null;
        if (relay != null) {
            try {
                relay.close();
            } catch (RuntimeException ignored) {
            }
        }
        try {
            cache.close();
        } catch (RuntimeException ignored) {
        }
        executor.shutdownNow();
    }

    private static void addRelease(List<Thread> list, PlaybackEngine session) {
        if (session == null) {
            return;
        }
        Thread t = session.releaseAsync();
        if (t != null) {
            list.add(t);
        }
    }

    // ------------------------------------------------------------- propriedades

    public ObjectProperty<Video> previewVideoProperty() {
        return previewVideo;
    }

    public BooleanProperty previewLoadingProperty() {
        return previewLoading;
    }

    /** Texto exibido no overlay de carregamento da prévia. */
    public StringProperty previewStatusProperty() {
        return previewStatus;
    }

    /** Texto da falha visível da prévia (vazio quando não há falha) — Fase D. */
    public StringProperty previewErrorProperty() {
        return previewError;
    }

    public BooleanProperty previewPlayingProperty() {
        return previewPlaying;
    }

    public LongProperty previewTimeProperty() {
        return previewTime;
    }

    /** Trecho já carregado do vídeo da prévia, em milissegundos. */
    public LongProperty previewBufferedProperty() {
        return previewBuffered;
    }

    /** Escurecimento da imagem da prévia no fim do vídeo (0 = normal, 1 = preta). */
    public DoubleProperty previewFadeProperty() {
        return previewFade;
    }

    /** Trecho já carregado do vídeo do show, em milissegundos. */
    public LongProperty showBufferedProperty() {
        return showBuffered;
    }

    /**
     * Escurecimento da imagem no fim do vídeo (0 = normal, 1 = preta) para o
     * telão, a aba Ao vivo e o espelho.
     */
    public DoubleProperty showFadeProperty() {
        return showFade;
    }

    public LongProperty previewLengthProperty() {
        return previewLength;
    }

    public ObjectProperty<Video> showVideoProperty() {
        return showVideo;
    }

    public BooleanProperty showActiveProperty() {
        return showActive;
    }

    public BooleanProperty showLoadingProperty() {
        return showLoading;
    }

    public BooleanProperty showPlayingProperty() {
        return showPlaying;
    }

    public LongProperty showTimeProperty() {
        return showTime;
    }

    public LongProperty showLengthProperty() {
        return showLength;
    }

    public DoubleProperty showVolumeProperty() {
        return showVolume;
    }

    public BooleanProperty showMutedProperty() {
        return showMuted;
    }

    public StringProperty showStatusProperty() {
        return showStatus;
    }

    /** Qualidade do show em uso agora (altura em pixels; 0 quando nada está no ar). */
    public IntegerProperty showQualityHeightProperty() {
        return showQualityHeightProperty;
    }

    /** Qualidade manual escolhida na tela do operador (0 = automática). */
    public IntegerProperty showManualQualityProperty() {
        return showManualQualityProperty;
    }

    /** Resolução, formato, taxa da rede, taxa necessária, buffer e qualidade do show, em tempo real. */
    public StringProperty showTelemetryProperty() {
        return showTelemetry;
    }

    /** Resolução em uso, formato, taxa da rede, buffer e qualidade da prévia, em tempo real (modal do operador). */
    public StringProperty previewTelemetryProperty() {
        return previewTelemetry;
    }

    public PlaylistService playlist() {
        return playlist;
    }

    public SettingsStore settingsStore() {
        return settingsStore;
    }
}
