package br.com.palco.media.resilience;

/**
 * Vigia de conteúdo: cuida da reprodução <b>depois</b> que o vídeo começou.
 *
 * <p>Os vigias de início do PlaybackService só valem até o primeiro quadro
 * chegar. Se o vídeo travar no meio (a imagem congela, o tempo para, o buffer
 * não avança), nada percebia: o telão ficava parado até o operador agir. Este
 * vigia recebe amostras periódicas do estado da reprodução e devolve uma
 * {@link Action}, em degraus, para o Palco se recuperar sozinho:</p>
 * <ol>
 *   <li>{@link Action#NUDGE} — o vídeo está tocando (não pausado) e ficou
 *       {@code freezeMs} sem avançar o tempo nem entregar quadro novo: o
 *       player é reposicionado no ponto atual (um "empurrão");</li>
 *   <li>{@link Action#REOPEN} — continua parado depois de reposicionar: o
 *       stream é reaberto no ponto atual (outra tentativa, do mesmo ponto);</li>
 *   <li>{@link Action#GIVE_UP} — continua parado depois de reabrir (ou os
 *       degraus já foram gastos): o Palco desiste e mostra a falha.</li>
 * </ol>
 *
 * <p>Dois casos especiais:</p>
 * <ul>
 *   <li><b>Imagem congelada com o tempo andando</b> (quadros informados,
 *       {@code frames >= 0}): o tempo avança mas nenhum quadro novo chega por
 *       {@code noFramesMs} → {@link Action#REOPEN} (reposicionar não resolve
 *       um decodificador parado);</li>
 *   <li><b>Esperando buffer com a rede entregando</b> ({@code buffering} e o
 *       download crescendo): não é travamento — é rede lenta, e quem age é a
 *       qualidade adaptativa. Só conta como congelamento se o download também
 *       parar.</li>
 * </ul>
 *
 * <p>Pausa do operador e player fora de reprodução não contam. Classe pura
 * (sem threads, sem JavaFX): o relógio e as amostras vêm de fora, o que a
 * deixa determinística nos testes.</p>
 */
public final class ContentWatchdog {

    public enum Action { NONE, NUDGE, REOPEN, GIVE_UP }

    /** Veredito de uma amostra: a ação e o motivo em pt-BR para o log. */
    public record Verdict(Action action, String reason) {
        public static final Verdict NONE = new Verdict(Action.NONE, "");

        public boolean acted() {
            return action != Action.NONE;
        }
    }

    /**
     * Amostra da reprodução. {@code frames} é a contagem acumulada de quadros
     * entregues ao sink (-1 quando não se aplica); {@code downloadedBytes} é o
     * que o relay já baixou (-1 quando o vídeo é local).
     */
    public record Sample(long nowMs, long positionMs, long frames, boolean playing, boolean paused, boolean buffering,
                         long downloadedBytes, long readBytes) {
    }

    /** Quanto o tempo precisa andar entre duas amostras para contar como avanço. */
    private static final long POS_STEP_MS = 150;
    /** Queda de posição maior que isto é um seek para trás (conta como avanço). */
    private static final long BACKWARD_SEEK_MS = 1_000;

    public static final long DEFAULT_FREEZE_MS = 3_000;
    public static final long DEFAULT_AFTER_NUDGE_MS = 6_000;
    public static final long DEFAULT_AFTER_REOPEN_MS = 6_000;
    public static final long DEFAULT_NO_FRAMES_MS = 2_500;

    private final long freezeMs;
    private final long afterNudgeMs;
    private final long afterReopenMs;
    private final long noFramesMs;
    private final int maxNudges;
    private final int maxReopens;

    private boolean primed;
    private boolean baselineReset;
    private boolean gaveUp;
    private long lastPos;
    private long lastFrames;
    private long lastDownloaded;
    private long lastFrameAt;
    private long frozenSince;
    private int step;
    private int nudges;
    private int reopens;

    public ContentWatchdog() {
        this(DEFAULT_FREEZE_MS, DEFAULT_AFTER_NUDGE_MS, DEFAULT_AFTER_REOPEN_MS, DEFAULT_NO_FRAMES_MS, 1, 1);
    }

    public ContentWatchdog(long freezeMs, long afterNudgeMs, long afterReopenMs, long noFramesMs,
                           int maxNudges, int maxReopens) {
        this.freezeMs = Math.max(1, freezeMs);
        this.afterNudgeMs = Math.max(1, afterNudgeMs);
        this.afterReopenMs = Math.max(1, afterReopenMs);
        this.noFramesMs = Math.max(1, noFramesMs);
        this.maxNudges = Math.max(0, maxNudges);
        this.maxReopens = Math.max(0, maxReopens);
    }

    /** Processa uma amostra e devolve o que fazer (na maioria das vezes, nada). */
    public Verdict sample(Sample s) {
        long now = s.nowMs();
        if (s.paused() || !s.playing()) {
            // Pausa do operador ou player fora de reprodução: não é travamento.
            primed = false;
            baselineReset = false;
            frozenSince = 0;
            step = 0;
            return Verdict.NONE;
        }
        if (gaveUp) {
            return Verdict.NONE;
        }
        if (!primed) {
            prime(s);
            return Verdict.NONE;
        }

        boolean moved;
        boolean newFrames;
        boolean newBytes;
        if (baselineReset) {
            // Amostra logo depois de um reposicionamento: a posição nova é a
            // base, não um avanço.
            baselineReset = false;
            moved = false;
            newFrames = false;
            newBytes = false;
        } else {
            moved = s.positionMs() >= lastPos + POS_STEP_MS || s.positionMs() < lastPos - BACKWARD_SEEK_MS;
            newFrames = s.frames() >= 0 && s.frames() > lastFrames;
            newBytes = s.downloadedBytes() > lastDownloaded;
        }
        lastPos = s.positionMs();
        lastFrames = s.frames();
        lastDownloaded = s.downloadedBytes();

        if (newFrames) {
            lastFrameAt = now;
        }
        if (moved || newFrames) {
            if (s.frames() >= 0 && !newFrames && now - lastFrameAt >= noFramesMs) {
                // O tempo anda mas a imagem não muda: decodificador parado.
                return reopenOrGiveUp(now, "o tempo anda mas nenhum quadro novo chegou em " + seconds(noFramesMs));
            }
            frozenSince = 0;
            step = 0;
            return Verdict.NONE;
        }

        if (s.buffering() && newBytes) {
            // Esperando buffer e a rede entregando: rede lenta, não travamento
            // (a qualidade adaptativa decide a troca).
            frozenSince = 0;
            step = 0;
            lastFrameAt = now;
            return Verdict.NONE;
        }

        if (frozenSince == 0) {
            frozenSince = now;
            return Verdict.NONE;
        }
        long elapsed = now - frozenSince;
        if (step == 0 && elapsed >= freezeMs) {
            if (nudges < maxNudges) {
                nudges++;
                step = 1;
                return new Verdict(Action.NUDGE, "parado há " + seconds(elapsed));
            }
            step = 1; // sem empurrão disponível: já passa a contar para a reabertura
        }
        if (step == 1 && elapsed >= freezeMs + afterNudgeMs) {
            return reopenOrGiveUp(now, "continua parado " + seconds(elapsed) + " depois de reposicionar");
        }
        if (step == 2 && elapsed >= freezeMs + afterNudgeMs + afterReopenMs) {
            gaveUp = true;
            return new Verdict(Action.GIVE_UP, "continua parado " + seconds(elapsed) + " depois de reabrir");
        }
        return Verdict.NONE;
    }

    /**
     * O reposicionamento pedido em {@link Action#NUDGE} foi aplicado: a próxima
     * amostra usa a posição nova como base (o salto do seek não conta como
     * avanço e o relógio do congelamento continua).
     */
    public void onNudgeApplied() {
        baselineReset = true;
    }

    /** Esquece o estado (a reprodução recomeçou do zero). */
    public void reset() {
        primed = false;
        baselineReset = false;
        gaveUp = false;
        lastPos = 0;
        lastFrames = 0;
        lastDownloaded = -1;
        lastFrameAt = 0;
        frozenSince = 0;
        step = 0;
        nudges = 0;
        reopens = 0;
    }

    public int nudges() {
        return nudges;
    }

    public int reopens() {
        return reopens;
    }

    public boolean gaveUp() {
        return gaveUp;
    }

    /**
     * O vídeo está parado agora (a última amostra não avançou)? Serve para a
     * sessão de mídia (Fase E) saber quando a recuperação acabou e o vídeo
     * voltou a andar.
     */
    public boolean frozen() {
        return frozenSince != 0;
    }

    private void prime(Sample s) {
        primed = true;
        baselineReset = false;
        lastPos = s.positionMs();
        lastFrames = s.frames();
        lastDownloaded = s.downloadedBytes();
        lastFrameAt = s.nowMs();
        frozenSince = 0;
        step = 0;
    }

    private Verdict reopenOrGiveUp(long now, String reason) {
        lastFrameAt = now;
        if (reopens < maxReopens) {
            reopens++;
            step = 2;
            return new Verdict(Action.REOPEN, reason);
        }
        gaveUp = true;
        return new Verdict(Action.GIVE_UP, reason);
    }

    private static String seconds(long ms) {
        long s = Math.max(1, Math.round(ms / 1000.0));
        return s + " s";
    }
}
