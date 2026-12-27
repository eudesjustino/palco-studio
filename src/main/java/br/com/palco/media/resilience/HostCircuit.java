package br.com.palco.media.resilience;

import java.net.URI;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * Um {@link CircuitBreaker} por servidor de vídeo (o <i>host</i> do link que o
 * yt-dlp devolveu, ex.: {@code rr3---sn-abc.googlevideo.com}).
 *
 * <p>Quando um servidor deixa de entregar os primeiros bytes várias vezes
 * seguidas (tempo esgotado, conexão recusada, resposta inválida — não a recusa
 * do link, que é tratada pela escada de acesso), o disjuntor daquele servidor
 * abre: as próximas tentativas naquele servidor falham na hora, sem repetir a
 * espera, e o Palco vai direto para outro endereço/plano. Passado o descanso,
 * um pedido de teste decide se o servidor voltou.</p>
 */
public final class HostCircuit {

    /** Falhas seguidas que abrem o disjuntor de um servidor. */
    public static final int DEFAULT_FAILURES = 3;
    /** Descanso de um servidor em aberto. */
    public static final long DEFAULT_OPEN_MS = 30_000;

    private final ConcurrentHashMap<String, CircuitBreaker> breakers = new ConcurrentHashMap<>();
    private final int failureThreshold;
    private final long openMs;
    private final LongSupplier clock;

    public HostCircuit() {
        this(DEFAULT_FAILURES, DEFAULT_OPEN_MS, System::currentTimeMillis);
    }

    public HostCircuit(int failureThreshold, long openMs, LongSupplier clock) {
        this.failureThreshold = Math.max(1, failureThreshold);
        this.openMs = Math.max(1, openMs);
        this.clock = clock == null ? System::currentTimeMillis : clock;
    }

    /** Host de um endereço (minúsculo, sem porta); "?" quando não dá para ler. */
    public static String hostOf(String url) {
        if (url == null || url.isBlank()) {
            return "?";
        }
        try {
            String host = URI.create(url.trim()).getHost();
            return host == null || host.isBlank() ? "?" : host.toLowerCase(Locale.ROOT);
        } catch (RuntimeException e) {
            return "?";
        }
    }

    private CircuitBreaker breaker(String url) {
        return breakers.computeIfAbsent(hostOf(url), host -> new CircuitBreaker(failureThreshold, openMs, clock));
    }

    /** O pedido a este servidor pode seguir agora? */
    public boolean allows(String url) {
        return breaker(url).allow();
    }

    /** O servidor entregou os primeiros bytes: fecha o disjuntor dele. */
    public void recordSuccess(String url) {
        breaker(url).recordSuccess();
    }

    /** O servidor não entregou os primeiros bytes: conta a falha (abre no limite). */
    public void recordFailure(String url) {
        breaker(url).recordFailure();
    }

    /** O teste saiu e a sessão foi fechada antes da resposta: libera outro teste. */
    public void abandon(String url) {
        breaker(url).abandon();
    }

    public long retryAfterMs(String url) {
        return breaker(url).retryAfterMs();
    }

    public int failures(String url) {
        return breaker(url).failures();
    }

    public CircuitBreaker.State state(String url) {
        return breaker(url).state();
    }

    /** Texto curto para o log: "host: aberto (3 falhas; nova tentativa em 12 s)". */
    public String describe(String url) {
        CircuitBreaker b = breaker(url);
        String host = hostOf(url);
        CircuitBreaker.State st = b.state();
        if (st == CircuitBreaker.State.CLOSED) {
            return host + ": fechado" + (b.failures() > 0 ? " (" + b.failures() + " falha(s))" : "");
        }
        long wait = (b.retryAfterMs() + 999) / 1000;
        return host + ": " + (st == CircuitBreaker.State.OPEN ? "aberto" : "meio aberto") + " (" + b.failures()
                + " falha(s)" + (st == CircuitBreaker.State.OPEN ? "; nova tentativa em " + wait + " s" : "") + ")";
    }

    /** Estado de todos os servidores vistos, em ordem de nome (diagnóstico). */
    public Map<String, String> snapshot() {
        Map<String, String> out = new TreeMap<>();
        for (Map.Entry<String, CircuitBreaker> e : breakers.entrySet()) {
            CircuitBreaker b = e.getValue();
            out.put(e.getKey(), b.state() + " (" + b.failures() + " falha(s))");
        }
        return out;
    }
}
