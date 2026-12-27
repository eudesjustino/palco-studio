package br.com.palco.media.session;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.function.LongSupplier;

/**
 * Sessão de mídia única: um vídeo pedido para a prévia ou para o show, com a
 * sua <b>máquina de estados</b> explícita (Fase E).
 *
 * <p>Antes, o andamento de cada pedido ficava espalhado em dezenas de flags do
 * {@code PlaybackService} (carregando, tocando, tentativa, prazo…). Agora cada
 * pedido é um objeto com identidade ({@code s1}, {@code s2}…), tela, vídeo,
 * estado atual, instante do primeiro quadro e o <b>histórico</b> de transições
 * com o motivo de cada uma — é esse histórico que vai para o log estruturado
 * ({@code eventos.jsonl}) e para o diagnóstico exportado.</p>
 *
 * <p>Quando o show assume o stream que a prévia está tocando, a <b>mesma
 * sessão</b> passa para a tela do show ({@link #handoff(String, String)}): não
 * existe uma segunda sessão para o mesmo vídeo e o mesmo buffer.</p>
 *
 * <p>A tabela de transições ({@link #allowed(MediaState, MediaState)}) é
 * permissiva com o que o app realmente faz (reabrir o player na troca de
 * qualidade, voltar a resolver numa nova tentativa) e proíbe o que indicaria
 * um estado corrompido (sair de ENDED, tocar sem passar por RESOLVING/OPENING).
 * Uma transição fora da tabela não derruba nada: é registrada com
 * {@code expected = false} e contada em {@link #unexpected()} para aparecer no
 * diagnóstico. Classe pura (relógio injetado), sem JavaFX.</p>
 */
public final class MediaSession {

    /** Quantas transições o histórico guarda (as mais antigas saem). */
    public static final int HISTORY_LIMIT = 64;

    /**
     * Uma transição de estado (ou a passagem de tela do handoff, com
     * {@code from == to}).
     *
     * @param atMs     instante do relógio injetado
     * @param expected {@code true} quando a transição está na tabela permitida
     */
    public record Change(MediaState from, MediaState to, String reason, long atMs, boolean expected) {
    }

    /** Quem acompanha a sessão (o PlaybackService grava cada mudança no log estruturado). */
    public interface Listener {
        void changed(MediaSession session, Change change);
    }

    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm:ss.SSS");

    private final String id;
    private final String videoId;
    private final String title;
    private final LongSupplier clock;
    private final Listener listener;
    private final long startedAtMs;
    private final Deque<Change> history = new ArrayDeque<>();
    private String screen;
    private MediaState state = MediaState.IDLE;
    private long stateSinceMs;
    private long firstFrameAtMs = -1;
    private int unexpected;

    private MediaSession(String id, String screen, String videoId, String title, LongSupplier clock, Listener listener) {
        this.id = id == null ? "" : id;
        this.screen = screen == null ? "" : screen;
        this.videoId = videoId == null ? "" : videoId;
        this.title = title == null ? "" : title;
        this.clock = clock == null ? System::currentTimeMillis : clock;
        this.listener = listener;
        this.startedAtMs = this.clock.getAsLong();
        this.stateSinceMs = startedAtMs;
    }

    /**
     * Abre uma sessão de mídia: {@code IDLE → RESOLVING} ("pedido recebido").
     *
     * @param id      identidade curta ("s1", "s2"…)
     * @param screen  "prévia" ou "show"
     * @param videoId id do vídeo (YouTube ou arquivo)
     * @param title   título para o diagnóstico
     * @param clock   relógio em milissegundos (injetável nos testes)
     * @param listener avisado a cada transição (pode ser null)
     */
    public static MediaSession begin(String id, String screen, String videoId, String title,
                                     LongSupplier clock, Listener listener) {
        MediaSession session = new MediaSession(id, screen, videoId, title, clock, listener);
        session.move(MediaState.RESOLVING, "pedido recebido");
        return session;
    }

    /**
     * Tenta ir para {@code next}. Devolve {@code true} quando a transição é
     * permitida pela tabela; uma transição não permitida é registrada mesmo
     * assim (com {@code expected = false}) para não esconder o problema.
     * Ir para o mesmo estado não faz nada.
     */
    public boolean to(MediaState next, String reason) {
        if (next == null || next == state) {
            return false;
        }
        Change change = move(next, reason);
        return change.expected();
    }

    /**
     * A mesma sessão passa para outra tela (o show assume o stream da prévia):
     * o estado continua o mesmo, o histórico registra a passagem.
     */
    public void handoff(String newScreen, String reason) {
        String from = screen;
        screen = newScreen == null ? "" : newScreen;
        String why = "passou de " + from + " para " + screen
                + (reason == null || reason.isBlank() ? "" : ": " + reason);
        record(new Change(state, state, why, clock.getAsLong(), true));
    }

    private Change move(MediaState next, String reason) {
        long now = clock.getAsLong();
        boolean expected = allowed(state, next);
        Change change = new Change(state, next, reason == null ? "" : reason, now, expected);
        state = next;
        stateSinceMs = now;
        if (next == MediaState.PLAYING && firstFrameAtMs < 0) {
            firstFrameAtMs = now;
        }
        if (!expected) {
            unexpected++;
        }
        record(change);
        return change;
    }

    private void record(Change change) {
        history.addLast(change);
        while (history.size() > HISTORY_LIMIT) {
            history.removeFirst();
        }
        if (listener != null) {
            try {
                listener.changed(this, change);
            } catch (RuntimeException ignored) {
                // quem escuta a sessão nunca pode atrapalhar a reprodução
            }
        }
    }

    /**
     * Tabela de transições permitidas. {@code ENDED} é aceito a partir de
     * qualquer estado diferente dele (o operador pode encerrar a qualquer
     * momento); de {@code FAILED} e {@code ENDED} não se volta a tocar — um
     * pedido novo é uma sessão nova.
     */
    public static boolean allowed(MediaState from, MediaState to) {
        if (from == null || to == null || from == to) {
            return false;
        }
        if (to == MediaState.ENDED) {
            return from != MediaState.ENDED;
        }
        return switch (from) {
            case IDLE -> to == MediaState.RESOLVING;
            case RESOLVING -> to == MediaState.OPENING || to == MediaState.RECOVERING || to == MediaState.FAILED;
            case OPENING -> to == MediaState.PLAYING || to == MediaState.PAUSED || to == MediaState.RECOVERING
                    || to == MediaState.FAILED;
            case PLAYING -> to == MediaState.PAUSED || to == MediaState.RECOVERING || to == MediaState.OPENING
                    || to == MediaState.FAILED;
            case PAUSED -> to == MediaState.PLAYING || to == MediaState.RECOVERING || to == MediaState.OPENING
                    || to == MediaState.FAILED;
            case RECOVERING -> to == MediaState.PLAYING || to == MediaState.OPENING || to == MediaState.PAUSED
                    || to == MediaState.FAILED;
            case FAILED, ENDED -> false;
        };
    }

    public String id() {
        return id;
    }

    public String screen() {
        return screen;
    }

    public String videoId() {
        return videoId;
    }

    public String title() {
        return title;
    }

    public MediaState state() {
        return state;
    }

    public long startedAtMs() {
        return startedAtMs;
    }

    public long stateSinceMs() {
        return stateSinceMs;
    }

    /** Instante do primeiro {@code PLAYING} (-1 enquanto não tocou). */
    public long firstFrameAtMs() {
        return firstFrameAtMs;
    }

    /** A sessão ainda está em andamento (ver {@link MediaState#active()}). */
    public boolean isActive() {
        return state.active();
    }

    /** Transições fora da tabela permitida desde o início (0 no caminho normal). */
    public int unexpected() {
        return unexpected;
    }

    /** Cópia do histórico, da transição mais antiga para a mais nova. */
    public List<Change> history() {
        return new ArrayList<>(history);
    }

    /** Quanto tempo a sessão levou do pedido ao primeiro quadro (-1 se não chegou a tocar). */
    public long startMillis() {
        return firstFrameAtMs < 0 ? -1 : firstFrameAtMs - startedAtMs;
    }

    /** Resumo de uma linha para a tela e o diagnóstico. */
    public String summary() {
        long now = clock.getAsLong();
        StringBuilder sb = new StringBuilder();
        sb.append(id).append(" · ").append(screen).append(" · ")
                .append(videoId.isBlank() ? "?" : videoId).append(" · ").append(state.label())
                .append(" há ").append(seconds(Math.max(0, now - stateSinceMs)));
        if (firstFrameAtMs >= 0) {
            sb.append(" · primeiro quadro em ").append(firstFrameAtMs - startedAtMs).append(" ms");
        }
        sb.append(" · ").append(history.size()).append(history.size() == 1 ? " transição" : " transições");
        if (unexpected > 0) {
            sb.append(" · ").append(unexpected).append(unexpected == 1 ? " inesperada" : " inesperadas");
        }
        return sb.toString();
    }

    /** Histórico completo em linhas de texto (para o diagnóstico exportado). */
    public String historyText() {
        StringBuilder sb = new StringBuilder();
        sb.append("Sessão ").append(id).append(" — ").append(screen).append(" — ")
                .append(videoId.isBlank() ? "?" : videoId)
                .append(title.isBlank() ? "" : " — " + title).append('\n');
        for (Change c : history) {
            sb.append("  ").append(clock(c.atMs())).append("  +").append(c.atMs() - startedAtMs).append(" ms  ")
                    .append(c.from()).append(" → ").append(c.to());
            if (!c.reason().isBlank()) {
                sb.append("  ").append(c.reason());
            }
            if (!c.expected()) {
                sb.append("  [transição inesperada]");
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    private static String clock(long ms) {
        return Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).toLocalTime().format(CLOCK);
    }

    private static String seconds(long ms) {
        long s = ms / 1000;
        if (s < 60) {
            return s + " s";
        }
        return (s / 60) + " min " + (s % 60) + " s";
    }

    @Override
    public String toString() {
        return "MediaSession[" + summary() + "]";
    }
}
