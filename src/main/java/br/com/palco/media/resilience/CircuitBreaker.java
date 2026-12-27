package br.com.palco.media.resilience;

import java.util.function.LongSupplier;

/**
 * Disjuntor (circuit breaker) para um recurso que falha em sequência — no Palco,
 * um servidor de vídeo que não entrega os primeiros bytes.
 *
 * <p>Estados: <b>fechado</b> (deixa passar tudo; conta as falhas seguidas),
 * <b>aberto</b> (recusa na hora por {@link #openMs()} — falha rápida em vez de
 * esperar o mesmo tempo limite de novo) e <b>meio aberto</b> (vencido o
 * descanso, deixa passar <i>um</i> pedido de teste). O teste que dá certo fecha
 * o disjuntor e zera as falhas; o que falha abre de novo por mais um descanso.
 * Um teste abandonado sem resposta ({@link #abandon()}) libera outro.</p>
 *
 * <p>Sem relógio de parede no estado: o tempo vem de um {@code LongSupplier}
 * (injetável nos testes). Tudo é sincronizado: o relay chama de várias threads.</p>
 */
public final class CircuitBreaker {

    public enum State { CLOSED, OPEN, HALF_OPEN }

    private final int failureThreshold;
    private final long openMs;
    private final LongSupplier clock;

    private State state = State.CLOSED;
    private int failures;
    private long openedAt;
    private boolean probeInFlight;

    public CircuitBreaker(int failureThreshold, long openMs) {
        this(failureThreshold, openMs, System::currentTimeMillis);
    }

    public CircuitBreaker(int failureThreshold, long openMs, LongSupplier clock) {
        this.failureThreshold = Math.max(1, failureThreshold);
        this.openMs = Math.max(1, openMs);
        this.clock = clock == null ? System::currentTimeMillis : clock;
    }

    /**
     * O pedido pode seguir? Fechado: sim. Aberto dentro do descanso: não. Aberto
     * com o descanso vencido: passa um pedido de teste (meio aberto). Meio
     * aberto com teste em andamento: não.
     */
    public synchronized boolean allow() {
        long now = clock.getAsLong();
        switch (state) {
            case CLOSED:
                return true;
            case OPEN:
                if (now - openedAt < openMs) {
                    return false;
                }
                state = State.HALF_OPEN;
                probeInFlight = true;
                return true;
            case HALF_OPEN:
            default:
                if (probeInFlight) {
                    return false;
                }
                probeInFlight = true;
                return true;
        }
    }

    /** O pedido passou e o recurso respondeu: fecha o disjuntor e zera as falhas. */
    public synchronized void recordSuccess() {
        state = State.CLOSED;
        failures = 0;
        probeInFlight = false;
    }

    /** O pedido passou e falhou: conta a falha; no limite (ou num teste), abre o disjuntor. */
    public synchronized void recordFailure() {
        long now = clock.getAsLong();
        failures++;
        probeInFlight = false;
        if (state == State.HALF_OPEN || failures >= failureThreshold) {
            state = State.OPEN;
            openedAt = now;
        }
    }

    /**
     * O pedido de teste saiu, mas a sessão foi fechada antes de dar resposta
     * (o operador trocou de vídeo): libera outro teste em vez de deixar o
     * disjuntor meio aberto preso para sempre.
     */
    public synchronized void abandon() {
        if (state == State.HALF_OPEN) {
            probeInFlight = false;
        }
    }

    /** Estado agora (um disjuntor aberto cujo descanso venceu já aparece como meio aberto). */
    public synchronized State state() {
        if (state == State.OPEN && clock.getAsLong() - openedAt >= openMs) {
            return State.HALF_OPEN;
        }
        return state;
    }

    /** Quanto falta para o descanso acabar (0 quando não está aberto). */
    public synchronized long retryAfterMs() {
        if (state != State.OPEN) {
            return 0;
        }
        long left = openMs - (clock.getAsLong() - openedAt);
        return Math.max(0, left);
    }

    /** Falhas seguidas contadas desde o último sucesso. */
    public synchronized int failures() {
        return failures;
    }

    public int failureThreshold() {
        return failureThreshold;
    }

    public long openMs() {
        return openMs;
    }
}
