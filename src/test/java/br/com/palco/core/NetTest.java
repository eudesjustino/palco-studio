package br.com.palco.core;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Novas tentativas automáticas para ações de rede: repete, desiste e não insiste em erro definitivo. */
class NetTest {
    private final long[] backoffOriginal = Net.backoffMs;
    private final int jitterOriginal = Net.jitterMs;
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private HttpServer server;

    @BeforeEach
    void semEspera() {
        Net.backoffMs = new long[]{0};
        Net.jitterMs = 0;
    }

    @AfterEach
    void restaurar() {
        Net.backoffMs = backoffOriginal;
        Net.jitterMs = jitterOriginal;
        if (server != null) {
            server.stop(0);
        }
    }

    private URI atender(AtomicInteger calls, int falhas, int statusFalha, String corpo) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            int n = calls.incrementAndGet();
            int status = n <= falhas ? statusFalha : 200;
            byte[] bytes = (status == 200 ? corpo : "erro").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/dados");
    }

    private HttpRequest req(URI uri) {
        return HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(5)).GET().build();
    }

    @Test
    void repeteAteDarCertoQuandoOServidorEstaOcupado() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        URI uri = atender(calls, 2, 503, "ok");
        HttpResponse<String> response = Net.send(client, req(uri), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());
        assertEquals("ok", response.body());
        assertEquals(3, calls.get());
    }

    @Test
    void desisteDepoisDasTentativasEPropagaOErro() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        URI uri = atender(calls, 99, 500, "nunca");
        IOException erro = assertThrows(IOException.class,
                () -> Net.send(client, req(uri), HttpResponse.BodyHandlers.ofString()));
        assertEquals(3, calls.get());
        assertEquals(true, erro.getMessage().contains("500"));
    }

    @Test
    void erro404NaoEInsistido() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        URI uri = atender(calls, 99, 404, "nunca");
        assertThrows(IOException.class, () -> Net.send(client, req(uri), HttpResponse.BodyHandlers.ofString()));
        assertEquals(1, calls.get());
    }

    @Test
    void quedaDeConexaoTambemERepetida() throws Exception {
        int porta;
        try (ServerSocket socket = new ServerSocket(0)) {
            porta = socket.getLocalPort();
        }
        URI uri = URI.create("http://127.0.0.1:" + porta + "/dados");
        assertThrows(IOException.class, () -> Net.send(client, req(uri), HttpResponse.BodyHandlers.ofString()));

        AtomicInteger calls = new AtomicInteger();
        IOException erro = assertThrows(IOException.class, () -> Net.retry("teste", 3, null, () -> {
            calls.incrementAndGet();
            throw new IOException("conexão caiu");
        }));
        assertEquals(3, calls.get());
        assertEquals("conexão caiu", erro.getMessage());
    }

    @Test
    void primeiraTentativaBoaNaoRepeteEAvisaQuandoTentaDeNovo() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        URI uri = atender(calls, 0, 500, "ok");
        HttpResponse<String> response = Net.send(client, req(uri), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());
        assertEquals(1, calls.get());

        AtomicInteger falhas = new AtomicInteger();
        AtomicInteger avisos = new AtomicInteger();
        String valor = Net.retry("teste", 3, aviso -> avisos.incrementAndGet(), () -> {
            if (falhas.incrementAndGet() < 3) {
                throw new IOException("sem rede");
            }
            return "pronto";
        });
        assertEquals("pronto", valor);
        assertEquals(3, falhas.get());
        assertEquals(2, avisos.get());
    }
}
