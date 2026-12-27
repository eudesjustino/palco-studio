package br.com.palco.media.relay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import br.com.palco.media.ResolvedStream;
import br.com.palco.media.resilience.CircuitBreaker;
import br.com.palco.media.resilience.HostCircuit;

/**
 * Disjuntor por servidor de vídeo ligado ao relay de verdade (Fase D), com
 * servidores HTTP locais:
 * <ul>
 *   <li>um servidor que responde lixo (Content-Range inválido) conta falha e,
 *       no limite, abre o disjuntor;</li>
 *   <li>com o disjuntor aberto, a próxima abertura falha na hora com
 *       {@link MediaRelay.CircuitOpenException}, sem abrir conexão;</li>
 *   <li>vencido o descanso, um pedido de teste que dá certo fecha o disjuntor
 *       e zera as falhas;</li>
 *   <li>o teste fechado antes da resposta (operador trocou de vídeo) não deixa
 *       o disjuntor preso: libera outro teste.</li>
 * </ul>
 */
class RelayCircuitTest {

    @TempDir
    Path tempDir;

    private final List<Server> servers = new ArrayList<>();
    private MediaRelay relay;
    private final AtomicLong clock = new AtomicLong(1_000_000);

    @BeforeEach
    void setUp() {
        RelayTrack.lookaheadBytes = 256 * 1024;
        RelayTrack.hedgeDelayMs = 200;
    }

    @AfterEach
    void tearDown() {
        RelayTrack.lookaheadBytes = RelayTrack.LOOKAHEAD_BYTES;
        RelayTrack.hedgeDelayMs = 400;
        if (relay != null) {
            relay.close();
        }
        for (Server s : servers) {
            s.close();
        }
    }

    private static byte[] bytes(int size, long seed) {
        byte[] data = new byte[size];
        new Random(seed).nextBytes(data);
        return data;
    }

    private Server server(byte[] data) throws IOException {
        Server s = new Server(data);
        servers.add(s);
        return s;
    }

    private MediaRelay relayWith(HostCircuit circuit) throws IOException {
        relay = new MediaRelay(tempDir.resolve("tmp"), id -> true, null, circuit);
        return relay;
    }

    private static void await(String what, long timeoutMs, BooleanSupplier condition) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        assertTrue(condition.getAsBoolean(), "tempo esgotado esperando: " + what);
    }

    @Test
    void servidorQueRespondeLixoAbreODisjuntorEProximaAberturaRecusaNaHora() throws Exception {
        Server s = server(bytes(64_000, 1));
        s.badRange = true;
        HostCircuit circuit = new HostCircuit(1, 60_000, clock::get);
        MediaRelay r = relayWith(circuit);
        ResolvedStream stream = ResolvedStream.remote(s.url(), null, "teste", s.data.length);

        RelaySession session = r.open(stream);
        assertFalse(session.awaitReady(5_000), "o servidor respondeu lixo: não deve ficar pronto");
        assertNotNull(session.error());
        assertTrue(session.error().contains("Content-Range"), session.error());
        session.close();
        await("falha contada no disjuntor", 2_000, () -> circuit.failures(s.url()) == 1);
        assertEquals(CircuitBreaker.State.OPEN, circuit.state(s.url()));

        int requestsBefore = s.requests.get();
        long t0 = System.nanoTime();
        MediaRelay.CircuitOpenException ex = assertThrows(MediaRelay.CircuitOpenException.class,
                () -> r.open(stream));
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000;
        assertTrue(elapsedMs < 250, "a recusa tem de ser na hora (" + elapsedMs + " ms)");
        assertEquals("127.0.0.1", ex.host());
        assertEquals(1, ex.failures());
        assertTrue(ex.retryAfterMs() > 0 && ex.retryAfterMs() <= 60_000, "retryAfterMs=" + ex.retryAfterMs());
        assertTrue(ex.getMessage().contains("127.0.0.1"), ex.getMessage());
        assertEquals(requestsBefore, s.requests.get(), "com o disjuntor aberto nem abre conexão");
    }

    @Test
    void depoisDoDescansoUmTesteBemSucedidoFechaODisjuntorEZeraAsFalhas() throws Exception {
        Server s = server(bytes(64_000, 2));
        s.badRange = true;
        HostCircuit circuit = new HostCircuit(2, 30_000, clock::get);
        MediaRelay r = relayWith(circuit);
        ResolvedStream stream = ResolvedStream.remote(s.url(), null, "teste", s.data.length);

        for (int i = 0; i < 2; i++) {
            RelaySession failed = r.open(stream);
            assertFalse(failed.awaitReady(5_000), "tentativa " + i + " deveria falhar");
            failed.close();
        }
        await("duas falhas contadas", 2_000, () -> circuit.failures(s.url()) == 2);
        assertEquals(CircuitBreaker.State.OPEN, circuit.state(s.url()));
        assertThrows(MediaRelay.CircuitOpenException.class, () -> r.open(stream), "aberto durante o descanso");

        s.badRange = false;
        clock.addAndGet(30_000);
        assertEquals(CircuitBreaker.State.HALF_OPEN, circuit.state(s.url()));

        RelaySession probe = r.open(stream);
        assertTrue(probe.awaitReady(5_000), "o servidor recuperado deve entregar os primeiros bytes");
        await("disjuntor fechado depois do sucesso", 2_000,
                () -> circuit.state(s.url()) == CircuitBreaker.State.CLOSED);
        assertEquals(0, circuit.failures(s.url()));
        assertTrue(circuit.allows(s.url()));
        probe.close();
    }

    @Test
    void sessaoDeTesteFechadaAntesDaRespostaLiberaOutroTeste() throws Exception {
        Server s = server(bytes(64_000, 3));
        s.badRange = true;
        HostCircuit circuit = new HostCircuit(1, 30_000, clock::get);
        MediaRelay r = relayWith(circuit);
        ResolvedStream stream = ResolvedStream.remote(s.url(), null, "teste", s.data.length);

        RelaySession failed = r.open(stream);
        assertFalse(failed.awaitReady(5_000));
        failed.close();
        await("falha contada", 2_000, () -> circuit.failures(s.url()) == 1);
        assertEquals(CircuitBreaker.State.OPEN, circuit.state(s.url()));

        clock.addAndGet(30_000);
        assertEquals(CircuitBreaker.State.HALF_OPEN, circuit.state(s.url()));

        // O servidor agora demora: a sessão de teste é fechada antes da resposta.
        s.badRange = false;
        s.headerDelayMs = 1_500;
        RelaySession probe = r.open(stream);
        assertEquals(CircuitBreaker.State.HALF_OPEN, circuit.state(s.url()));
        assertFalse(circuit.allows(s.url()), "teste em andamento: outro pedido espera");
        probe.close();

        await("teste abandonado libera outro", 3_000,
                () -> circuit.state(s.url()) == CircuitBreaker.State.HALF_OPEN && circuit.allows(s.url()));
    }

    @Test
    void recusaDoLinkNaoContaComoFalhaDoServidor() throws Exception {
        Server s = server(bytes(64_000, 4));
        s.status = 403;
        HostCircuit circuit = new HostCircuit(1, 30_000, clock::get);
        MediaRelay r = relayWith(circuit);
        ResolvedStream stream = ResolvedStream.remote(s.url(), null, "teste", s.data.length);

        RelaySession session = r.open(stream);
        assertFalse(session.awaitReady(4_000), "403 não entrega bytes");
        session.close();
        Thread.sleep(200);
        assertEquals(0, circuit.failures(s.url()), "403 é tratado pela escada de acesso, não pelo disjuntor");
        assertEquals(CircuitBreaker.State.CLOSED, circuit.state(s.url()));
        assertTrue(circuit.allows(s.url()), "o servidor segue liberado para a próxima tentativa da escada");
    }

    /** Servidor de vídeo falso com defeitos programáveis. */
    private static final class Server implements AutoCloseable {
        private final HttpServer server;
        final byte[] data;
        /** Responde 206 com Content-Range inválido. */
        volatile boolean badRange;
        volatile int status = 206;
        /** Atraso antes de mandar os cabeçalhos. */
        volatile long headerDelayMs;
        final AtomicInteger requests = new AtomicInteger();

        Server(byte[] data) throws IOException {
            this.data = data;
            server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            server.createContext("/v", this::handle);
            server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
            server.start();
        }

        String url() {
            return "http://127.0.0.1:" + server.getAddress().getPort() + "/v";
        }

        private void handle(HttpExchange ex) throws IOException {
            try {
                requests.incrementAndGet();
                if (headerDelayMs > 0) {
                    try {
                        Thread.sleep(headerDelayMs);
                    } catch (InterruptedException e) {
                        ex.close();
                        return;
                    }
                }
                int code = status;
                if (code != 206) {
                    ex.sendResponseHeaders(code, -1);
                    ex.close();
                    return;
                }
                String range = ex.getRequestHeaders().getFirst("Range");
                long start = 0;
                if (range != null && range.startsWith("bytes=")) {
                    String spec = range.substring(6);
                    int dash = spec.indexOf('-');
                    if (dash > 0) {
                        start = Long.parseLong(spec.substring(0, dash));
                    }
                }
                if (start >= data.length) {
                    ex.sendResponseHeaders(416, -1);
                    ex.close();
                    return;
                }
                long len = data.length - start;
                ex.getResponseHeaders().set("Accept-Ranges", "bytes");
                ex.getResponseHeaders().set("Content-Range",
                        badRange ? "lixo" : "bytes " + start + "-" + (data.length - 1) + "/" + data.length);
                ex.sendResponseHeaders(206, len);
                try (OutputStream out = ex.getResponseBody()) {
                    out.write(data, (int) start, (int) len);
                }
            } catch (IOException ignored) {
                // cliente fechou a conexão
            } finally {
                ex.close();
            }
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
