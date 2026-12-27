package br.com.palco.media.relay;

import br.com.palco.media.ResolvedStream;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * O relay é o coração da reprodução online: o app baixa o stream e o VLC lê de
 * 127.0.0.1. Estes testes usam um "servidor de vídeo" falso (HTTP local) para
 * conferir o que importa na prática: entrega completa, retomada depois de uma
 * queda no meio, seek para frente e para trás, link recusado (403) e as duas
 * faixas (vídeo + áudio DASH).
 */
class MediaRelayTest {

    @TempDir
    Path tempDir;

    private FakeUpstream upstream;
    private MediaRelay relay;

    @BeforeEach
    void setUp() throws Exception {
        // Limite de leitura adiantada pequeno: os testes exercitam o reinício do
        // download (seek) sem precisar baixar 32 MB.
        RelayTrack.lookaheadBytes = 256 * 1024;
        upstream = new FakeUpstream();
        relay = new MediaRelay(tempDir.resolve("tmp"));
    }

    @AfterEach
    void tearDown() {
        RelayTrack.lookaheadBytes = RelayTrack.LOOKAHEAD_BYTES;
        if (relay != null) {
            relay.close();
        }
        if (upstream != null) {
            upstream.close();
        }
    }

    private static byte[] bytes(int size, long seed) {
        byte[] data = new byte[size];
        new Random(seed).nextBytes(data);
        return data;
    }

    @Test
    void entregaOArquivoInteiroComRange() throws Exception {
        byte[] data = bytes(300_000, 1);
        upstream.serve(data);
        RelaySession session = relay.open(ResolvedStream.remote(upstream.url(), null, "teste", data.length));
        assertTrue(session.awaitReady(3_000), "os primeiros bytes devem chegar ao buffer");
        assertFalse(session.hasAudio());
        assertEquals(data.length, session.totalBytes());

        Response r = get(session.videoUrl(), "bytes=0-");
        assertEquals(206, r.status);
        assertEquals("bytes 0-" + (data.length - 1) + "/" + data.length, r.contentRange);
        assertEquals("bytes", r.acceptRanges);
        assertArrayEquals(data, r.body);
        assertTrue(upstream.ranges.contains("bytes=0-"));
        session.close();
    }

    @Test
    void retomaDepoisDeQuedaNoMeioDoStream() throws Exception {
        byte[] data = bytes(400_000, 2);
        upstream.serve(data);
        // A primeira conexão entrega só 120 KB e cai (o servidor fecha antes do
        // tamanho prometido, como acontece quando o YouTube corta a conexão).
        upstream.dropFirstAfter = 120_000;
        RelaySession session = relay.open(ResolvedStream.remote(upstream.url(), null, "teste", data.length));
        assertTrue(session.awaitReady(3_000));

        Response r = get(session.videoUrl(), "bytes=0-");
        assertEquals(206, r.status);
        assertArrayEquals(data, r.body, "o VLC deve receber o arquivo inteiro mesmo com a queda");
        assertTrue(upstream.requests.get() >= 2, "deve ter reconectado");
        // A retomada pede do último byte que realmente chegou (a conexão pode
        // ter sido cortada alguns KB antes dos 120.000 prometidos pelo servidor).
        assertTrue(upstream.ranges.stream().anyMatch(x -> startOf(x) >= 100_000),
                "a retomada deve pedir do ponto onde parou: " + upstream.ranges);
        session.close();
    }

    @Test
    void seekParaFrenteReiniciaODownloadNoPontoPedido() throws Exception {
        byte[] data = bytes(800_000, 3);
        upstream.serve(data);
        RelaySession session = relay.open(ResolvedStream.remote(upstream.url(), null, "teste", data.length));
        assertTrue(session.awaitReady(3_000));

        // Lê só o começo (como o VLC ao abrir o arquivo).
        Response head = get(session.videoUrl(), "bytes=0-65535");
        assertEquals(206, head.status);
        assertEquals(65_536, head.body.length);

        // Seek: o VLC pede um trecho bem à frente do que foi baixado.
        Response jumped = get(session.videoUrl(), "bytes=600000-");
        assertEquals(206, jumped.status);
        assertEquals("bytes 600000-" + (data.length - 1) + "/" + data.length, jumped.contentRange);
        byte[] expected = new byte[data.length - 600_000];
        System.arraycopy(data, 600_000, expected, 0, expected.length);
        assertArrayEquals(expected, jumped.body);
        assertTrue(upstream.ranges.contains("bytes=600000-"), "o upstream deve ser reiniciado no ponto do seek: " + upstream.ranges);
        assertEquals(data.length, session.downloadedBytes(), "depois do seek o buffer vai até o fim");
        session.close();
    }

    @Test
    void seekParaTrasTambemFunciona() throws Exception {
        byte[] data = bytes(800_000, 4);
        upstream.serve(data);
        RelaySession session = relay.open(ResolvedStream.remote(upstream.url(), null, "teste", data.length));
        assertTrue(session.awaitReady(3_000));

        Response far = get(session.videoUrl(), "bytes=600000-600100");
        assertEquals(206, far.status);
        assertEquals(101, far.body.length);
        assertTrue(upstream.ranges.contains("bytes=600000-"), "ir para frente reinicia em 600000: " + upstream.ranges);

        Response back = get(session.videoUrl(), "bytes=1000-5000");
        assertEquals(206, back.status);
        byte[] expected = new byte[4001];
        System.arraycopy(data, 1000, expected, 0, expected.length);
        assertArrayEquals(expected, back.body);
        assertTrue(upstream.ranges.contains("bytes=1000-"), "voltar deve reiniciar o download em 1000: " + upstream.ranges);
        session.close();
    }

    @Test
    void seekParaTrasDepoisDeBaixarAteOFim() throws Exception {
        // Cenário real (espelho da tela "Ao vivo"): o VLC lê o índice no fim do
        // arquivo, o relay reinicia o download ali e baixa até o fim (EOF); em
        // seguida o VLC volta para o começo. O worker não pode ter morrido no EOF.
        byte[] data = bytes(800_000, 12);
        upstream.serve(data);
        RelaySession session = relay.open(ResolvedStream.remote(upstream.url(), null, "teste", data.length));
        assertTrue(session.awaitReady(3_000));

        Response tail = get(session.videoUrl(), "bytes=600000-");
        assertEquals(206, tail.status);
        byte[] expectedTail = new byte[data.length - 600_000];
        System.arraycopy(data, 600_000, expectedTail, 0, expectedTail.length);
        assertArrayEquals(expectedTail, tail.body);
        assertEquals(data.length, session.downloadedBytes());

        Response back = get(session.videoUrl(), "bytes=1000-5000");
        assertEquals(206, back.status, "voltar para o começo depois do fim do arquivo deve funcionar");
        byte[] expected = new byte[4001];
        System.arraycopy(data, 1000, expected, 0, expected.length);
        assertArrayEquals(expected, back.body);
        session.close();
    }

    @Test
    void linkRecusadoCom403ViraErroSemFicarPreso() throws Exception {
        upstream.status = 403;
        RelaySession session = relay.open(ResolvedStream.remote(upstream.url(), null, "teste", 1000));
        long t0 = System.nanoTime();
        assertFalse(session.awaitReady(3_000), "não há bytes para começar");
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000;
        assertNotNull(session.error());
        assertTrue(session.error().contains("403"), "o erro deve dizer o que houve: " + session.error());
        assertTrue(elapsedMs < 2_500, "um 403 é definitivo: não pode esperar o tempo todo (" + elapsedMs + " ms)");

        Response r = get(session.videoUrl(), "bytes=0-");
        assertEquals(503, r.status);
        session.close();
    }

    @Test
    void dashEntregaVideoEAudioEmFaixasSeparadas() throws Exception {
        byte[] video = bytes(250_000, 5);
        byte[] audio = bytes(120_000, 6);
        upstream.serve(video);
        FakeUpstream audioUpstream = new FakeUpstream();
        audioUpstream.serve(audio);
        try {
            RelaySession session = relay.open(ResolvedStream.remote(upstream.url(), audioUpstream.url(), "teste", video.length));
            assertTrue(session.awaitReady(3_000), "vídeo e áudio prontos");
            assertTrue(session.hasAudio());
            assertNotNull(session.audioUrl());
            assertFalse(session.videoUrl().equals(session.audioUrl()));
            assertEquals(video.length, session.totalBytes(), "a barra de buffer segue o vídeo");

            Response v = get(session.videoUrl(), "bytes=0-");
            Response a = get(session.audioUrl(), "bytes=0-");
            assertEquals(206, v.status);
            assertEquals(206, a.status);
            assertArrayEquals(video, v.body);
            assertArrayEquals(audio, a.body);
            session.close();
        } finally {
            audioUpstream.close();
        }
    }

    @Test
    void headRespondeSemCorpo() throws Exception {
        byte[] data = bytes(200_000, 7);
        upstream.serve(data);
        RelaySession session = relay.open(ResolvedStream.remote(upstream.url(), null, "teste", data.length));
        assertTrue(session.awaitReady(3_000));
        HttpURLConnection conn = (HttpURLConnection) URI.create(session.videoUrl()).toURL().openConnection();
        conn.setRequestMethod("HEAD");
        conn.setRequestProperty("Range", "bytes=0-");
        conn.setConnectTimeout(3_000);
        conn.setReadTimeout(5_000);
        assertEquals(206, conn.getResponseCode());
        assertEquals("bytes 0-" + (data.length - 1) + "/" + data.length, conn.getHeaderField("Content-Range"));
        assertEquals(data.length, conn.getContentLengthLong());
        conn.disconnect();
        session.close();
    }

    @Test
    void fecharSessaoApagaOCacheELiberaOEndereco() throws Exception {
        byte[] data = bytes(150_000, 8);
        upstream.serve(data);
        RelaySession session = relay.open(ResolvedStream.remote(upstream.url(), null, "teste", data.length));
        assertTrue(session.awaitReady(3_000));
        String url = session.videoUrl();
        assertEquals(206, get(url, "bytes=0-").status);
        Path dir = tempDir.resolve("tmp").resolve("relay");
        assertTrue(countFiles(dir) > 0, "o cache local deve existir enquanto a sessão está aberta");

        session.close();
        Response gone = get(url, "bytes=0-");
        assertEquals(404, gone.status, "sessão fechada não atende mais");
        // A limpeza dos arquivos roda na thread de fechamento.
        long deadline = System.currentTimeMillis() + 3_000;
        while (countFiles(dir) > 0 && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }
        assertEquals(0, countFiles(dir), "o cache da sessão deve ser apagado ao fechar");
    }

    @Test
    void duasSessoesTemEnderecosProprios() throws Exception {
        byte[] a = bytes(140_000, 9);
        byte[] b = bytes(160_000, 10);
        upstream.serve(a);
        RelaySession s1 = relay.open(ResolvedStream.remote(upstream.url(), null, "a", a.length));
        assertTrue(s1.awaitReady(3_000));
        upstream.serve(b);
        RelaySession s2 = relay.open(ResolvedStream.remote(upstream.url(), null, "b", b.length));
        assertTrue(s2.awaitReady(3_000));
        assertFalse(s1.videoUrl().equals(s2.videoUrl()));
        assertArrayEquals(a, get(s1.videoUrl(), "bytes=0-").body);
        assertArrayEquals(b, get(s2.videoUrl(), "bytes=0-").body);
        s1.close();
        s2.close();
    }

    @Test
    void interpretaCabecalhosDeRange() {
        assertArrayEquals(new long[]{0, -1}, RelayTrack.parseRange("bytes=0-"));
        assertArrayEquals(new long[]{100, 199}, RelayTrack.parseRange("bytes=100-199"));
        assertNull(RelayTrack.parseRange("itens=0-"));
        assertNull(RelayTrack.parseRange("bytes=200-100"));
        assertNull(RelayTrack.parseRange("bytes=-500"));
        assertArrayEquals(new long[]{0, 1023, 12_345}, RelayTrack.parseContentRange("bytes 0-1023/12345"));
        assertArrayEquals(new long[]{0, 1023, -1}, RelayTrack.parseContentRange("bytes 0-1023/*"));
        assertNull(RelayTrack.parseContentRange(null));
    }

    @Test
    void offsetPorTempoAcompanhaOTamanho() throws Exception {
        byte[] data = bytes(300_000, 11);
        upstream.serve(data);
        RelaySession session = relay.open(ResolvedStream.remote(upstream.url(), null, "teste", data.length));
        assertTrue(session.awaitReady(3_000));
        assertEquals(150_000, session.offsetForTime(60_000, 120_000));
        assertEquals(0, session.offsetForTime(0, 120_000));
        assertEquals(300_000, session.offsetForTime(200_000, 120_000), "nunca passa do tamanho total");
        session.close();
    }

    // ------------------------------------------------------------------ apoio

    private static long countFiles(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) {
            return 0;
        }
        try (var list = Files.list(dir)) {
            return list.count();
        }
    }

    /** Offset inicial de um cabeçalho {@code bytes=N-} (ou -1). */
    private static long startOf(String range) {
        if (range == null || !range.startsWith("bytes=")) {
            return -1;
        }
        String spec = range.substring(6);
        int dash = spec.indexOf('-');
        try {
            return Long.parseLong(spec.substring(0, dash).trim());
        } catch (RuntimeException e) {
            return -1;
        }
    }

    private record Response(int status, String contentRange, String acceptRanges, byte[] body) {
    }

    private static Response get(String url, String range) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) URI.create(url).toURL().openConnection();
        conn.setConnectTimeout(3_000);
        conn.setReadTimeout(20_000);
        conn.setRequestProperty("Range", range);
        conn.setRequestProperty("User-Agent", "VLC/3.0.21 LibVLC/3.0.21");
        try {
            int status = conn.getResponseCode();
            InputStream in = status < 400 ? conn.getInputStream() : conn.getErrorStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            if (in != null) {
                byte[] buf = new byte[32 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                }
                in.close();
            }
            return new Response(status, conn.getHeaderField("Content-Range"), conn.getHeaderField("Accept-Ranges"), out.toByteArray());
        } finally {
            conn.disconnect();
        }
    }

    /** Servidor de vídeo falso: HTTP local com Range, tamanho total e queda simulada. */
    private static final class FakeUpstream implements AutoCloseable {
        private final HttpServer server;
        private volatile byte[] data = new byte[0];
        private volatile int status = 206;
        private volatile long dropFirstAfter = -1;
        final AtomicInteger requests = new AtomicInteger();
        final List<String> ranges = Collections.synchronizedList(new ArrayList<>());

        FakeUpstream() throws IOException {
            server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            server.createContext("/v", this::handle);
            server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
            server.start();
        }

        void serve(byte[] bytes) {
            this.data = bytes;
        }

        String url() {
            return "http://127.0.0.1:" + server.getAddress().getPort() + "/v";
        }

        private void handle(HttpExchange ex) throws IOException {
            try {
                int n = requests.incrementAndGet();
                String range = ex.getRequestHeaders().getFirst("Range");
                if (range != null) {
                    ranges.add(range);
                }
                if (status != 206) {
                    ex.sendResponseHeaders(status, -1);
                    return;
                }
                byte[] all = data;
                long start = 0;
                if (range != null && range.startsWith("bytes=")) {
                    String spec = range.substring(6);
                    int dash = spec.indexOf('-');
                    if (dash > 0) {
                        start = Long.parseLong(spec.substring(0, dash));
                    }
                }
                long len = all.length - start;
                ex.getResponseHeaders().set("Accept-Ranges", "bytes");
                ex.getResponseHeaders().set("Content-Type", "video/mp4");
                if (range != null) {
                    ex.getResponseHeaders().set("Content-Range", "bytes " + start + "-" + (all.length - 1) + "/" + all.length);
                    ex.sendResponseHeaders(206, len);
                } else {
                    ex.sendResponseHeaders(200, len);
                }
                OutputStream out = ex.getResponseBody();
                long dropAt = dropFirstAfter;
                if (dropAt >= 0 && n == 1) {
                    // Entrega só até o ponto de queda e fecha a conexão (corpo incompleto).
                    long cut = Math.min(dropAt, len);
                    out.write(all, (int) start, (int) cut);
                    out.flush();
                    ex.close();
                    return;
                }
                int chunk = 16 * 1024;
                long pos = start;
                while (pos < all.length) {
                    int size = (int) Math.min(chunk, all.length - pos);
                    out.write(all, (int) pos, size);
                    out.flush();
                    pos += size;
                }
                ex.close();
            } catch (IOException | RuntimeException ignored) {
                try {
                    ex.close();
                } catch (RuntimeException ignored2) {
                }
            }
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
