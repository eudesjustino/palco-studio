package br.com.palco.media.relay;

import br.com.palco.media.ResolvedStream;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Buffer como cache de reprodução (pedido da rodada 13): o vídeo que está na
 * Fila mantém o que já foi baixado para tocar, e tocar o mesmo vídeo de novo
 * não baixa tudo outra vez. Usa um servidor de vídeo falso que conta requisições.
 */
class BufferCacheTest {

    @TempDir
    Path tempDir;

    private final List<MediaRelay> relays = new ArrayList<>();
    private final List<Upstream> upstreams = new ArrayList<>();

    @AfterEach
    void tearDown() {
        RelayTrack.lookaheadBytes = RelayTrack.LOOKAHEAD_BYTES;
        for (MediaRelay r : relays) {
            try {
                r.close();
            } catch (RuntimeException ignored) {
            }
        }
        for (Upstream u : upstreams) {
            u.close();
        }
    }

    private static byte[] bytes(int size, long seed) {
        byte[] data = new byte[size];
        new Random(seed).nextBytes(data);
        return data;
    }

    private MediaRelay relay(java.util.function.Predicate<String> keep) throws IOException {
        MediaRelay r = new MediaRelay(tempDir.resolve("tmp"), keep);
        relays.add(r);
        return r;
    }

    private Upstream upstream(byte[] data) throws IOException {
        Upstream u = new Upstream(data);
        upstreams.add(u);
        return u;
    }

    @Test
    void videoDaFilaTocaDeNovoUsandoOBufferGuardado() throws Exception {
        RelayTrack.lookaheadBytes = 1_000_000;
        byte[] data = bytes(300_000, 21);
        Upstream up = upstream(data);
        ResolvedStream stream = ResolvedStream.remote(up.url(), null, "teste", data.length).withCacheKey("vidCACHE@1080");

        MediaRelay first = relay(id -> true);
        RelaySession s1 = first.open(stream);
        assertTrue(s1.awaitReady(3_000));
        assertArrayEquals(data, get(s1.videoUrl(), "bytes=0-").body);
        s1.close();

        assertEquals(1, first.buffers().count(), "o buffer do vídeo da Fila fica guardado");
        assertEquals(data.length, first.buffers().sizeBytes());
        int requestsBefore = up.requests.get();
        first.close(); // limpa a pasta do relay, mas não o buffer
        long bins;
        try (var list = Files.list(tempDir.resolve("tmp").resolve("buffer"))) {
            bins = list.filter(p -> p.getFileName().toString().endsWith(".bin")).count();
        }
        assertEquals(1, bins, "o buffer fica em disco depois de fechar o relay");

        // "Abrir o app de novo" e tocar o mesmo vídeo: tudo já está no buffer.
        MediaRelay second = relay(id -> true);
        RelaySession s2 = second.open(stream);
        assertTrue(s2.awaitReady(1_500), "abre na hora com o buffer guardado");
        assertArrayEquals(data, get(s2.videoUrl(), "bytes=0-").body);
        assertEquals(requestsBefore, up.requests.get(), "não baixa nada de novo do servidor");
        assertEquals(data.length, s2.downloadedBytes());
        s2.close();
        assertEquals(1, second.buffers().count(), "e o buffer continua guardado depois de tocar");
    }

    @Test
    void videoForaDaFilaNaoGuardaBuffer() throws Exception {
        byte[] data = bytes(200_000, 22);
        Upstream up = upstream(data);
        ResolvedStream stream = ResolvedStream.remote(up.url(), null, "teste", data.length).withCacheKey("vidFORA@1080");
        MediaRelay r = relay(id -> false);
        RelaySession s = r.open(stream);
        assertTrue(s.awaitReady(3_000));
        assertArrayEquals(data, get(s.videoUrl(), "bytes=0-").body);
        s.close();
        assertEquals(0, r.buffers().count());
        assertEquals(0, r.buffers().sizeBytes());
    }

    @Test
    void preCargaDaFilaEUsadaAoAbrirEOPrefixoSobreviveAoTocar() throws Exception {
        byte[] data = bytes(400_000, 23);
        Upstream up = upstream(data);
        ResolvedStream stream = ResolvedStream.remote(up.url(), null, "teste", data.length).withCacheKey("vidPRE@1080");
        MediaRelay r = relay(id -> true);

        assertTrue(r.prefetch().startAndWait(stream.cacheKey(), stream, 150_000, 10_000));
        assertTrue(r.prefetch().has(stream.cacheKey()));
        int afterPrefetch = up.requests.get();

        RelaySession s = r.open(stream);
        assertTrue(s.awaitReady(1_500), "a pré-carga deixa o vídeo abrir na hora");
        assertArrayEquals(data, get(s.videoUrl(), "bytes=0-").body);
        assertFalse(up.ranges.contains("bytes=0-"), "continua da pré-carga, não recomeça: " + up.ranges);
        assertTrue(up.ranges.stream().anyMatch(x -> x.startsWith("bytes=1")), "retoma perto de 150 KB: " + up.ranges);
        assertEquals(afterPrefetch + 1, up.requests.get());
        s.close();
        assertEquals(1, r.buffers().count(), "ao fechar, o que foi baixado vira o buffer guardado");
    }

    @Test
    void removerDaFilaApagaOPrefixoTambemNaPreCarga() throws Exception {
        byte[] data = bytes(200_000, 24);
        Upstream up = upstream(data);
        ResolvedStream stream = ResolvedStream.remote(up.url(), null, "teste", data.length).withCacheKey("vidREM@1080");
        MediaRelay r = relay(id -> true);
        assertTrue(r.prefetch().startAndWait(stream.cacheKey(), stream, 100_000, 10_000));
        assertTrue(r.prefetch().has(stream.cacheKey()));
        r.prefetch().removeVideo("vidREM");
        assertFalse(r.prefetch().has(stream.cacheKey()));
        long files;
        try (var list = Files.list(tempDir.resolve("tmp").resolve("prefetch"))) {
            files = list.count();
        }
        assertEquals(0, files);
    }

    // ------------------------------------------------------------------ apoio

    private record Response(int status, byte[] body) {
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
            return new Response(status, out.toByteArray());
        } finally {
            conn.disconnect();
        }
    }

    private static final class Upstream implements AutoCloseable {
        private final HttpServer server;
        final byte[] data;
        final AtomicInteger requests = new AtomicInteger();
        final List<String> ranges = Collections.synchronizedList(new ArrayList<>());

        Upstream(byte[] data) throws IOException {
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
                String range = ex.getRequestHeaders().getFirst("Range");
                if (range != null) {
                    ranges.add(range);
                }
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
                        "bytes " + start + "-" + (data.length - 1) + "/" + data.length);
                ex.sendResponseHeaders(206, len);
                OutputStream out = ex.getResponseBody();
                out.write(data, (int) start, (int) len);
                out.flush();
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
