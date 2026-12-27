package br.com.palco.media.resilience;

/**
 * Prazo total do início de uma reprodução: do clique do operador até o
 * primeiro quadro.
 *
 * <p>Os vigias por tentativa (sem leitura nova por 6 s, teto de 30 s) param
 * uma tentativa travada, mas a escada de tentativas podia somar vários prazos
 * (resolver, formato compatível, outro plano de acesso…) e o operador ficava
 * esperando muito tempo sem saber se ia tocar. Este prazo é um só, de ponta a
 * ponta: vencido, o Palco para de tentar e mostra a falha na hora.</p>
 *
 * <p>Classe pura: o relógio vem de fora ({@code nowMs}), sem estado global.</p>
 */
public final class StartDeadline {

    /** Prazo padrão (clique → primeiro quadro). */
    public static final long DEFAULT_TOTAL_MS = 25_000;

    private final long startedAt;
    private final long totalMs;

    public StartDeadline(long startedAt, long totalMs) {
        this.startedAt = startedAt;
        this.totalMs = Math.max(0, totalMs);
    }

    public static StartDeadline at(long nowMs, long totalMs) {
        return new StartDeadline(nowMs, totalMs);
    }

    public long startedAt() {
        return startedAt;
    }

    public long totalMs() {
        return totalMs;
    }

    /** Instante em que o prazo vence. */
    public long deadlineAt() {
        return startedAt + totalMs;
    }

    /** Quanto ainda falta (0 quando já venceu). */
    public long remaining(long nowMs) {
        return Math.max(0, deadlineAt() - nowMs);
    }

    public boolean expired(long nowMs) {
        return nowMs >= deadlineAt();
    }

    /** Fração do prazo já consumida, de 0 a 1 (para o progresso do aviso). */
    public double progress(long nowMs) {
        if (totalMs <= 0) {
            return 1;
        }
        return Math.max(0, Math.min(1, (nowMs - startedAt) / (double) totalMs));
    }

    /** Texto curto em pt-BR para o log e os avisos ("25 s"). */
    public static String describe(long ms) {
        long s = Math.max(1, Math.round(ms / 1000.0));
        return s + " s";
    }
}
