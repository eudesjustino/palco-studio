package br.com.palco.media.relay;

import br.com.palco.cache.CacheEntry;
import br.com.palco.cache.MediaCache;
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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Relay local com o cache local como fonte da verdade (Fase C): o que a sessão
 * baixou volta para {@code <dados>/cache} e o mesmo vídeo abre de novo do
 * disco, sem baixar tudo outra vez; a pré-carga por tempo do cache é adotada
 * como começo do buffer.
 */
class MediaRelayCacheTest {

    @TempDir
    Path tempDir;

    private final List<MediaRelay> relays = new ArrayList<>();
    private final List<MediaCache> caches = new ArrayList<>();
    private final List<Upstream> upstreams = new ArrayList<>();

    @BeforeEach
    void setUp() {
        RelayTrack.lookaheadBytes = 1_000_000;
    }

    @AfterEach
    void tearDown() {
        RelayTrack.lookaheadBytes = RelayTrack.LOOKAHEAD_BYTES;
        for (MediaRelay r : relays) {
            try {
                r.close();
            } catch (RuntimeException ignored) {
            }
        }
        for (MediaCache c : caches) {
            try {
                c.close();
            } catch (RuntimeException ignored) {
            }
        }
        for (Upstream u : upstreams) {
            u.close();
        }
    }

    private MediaCache cache() {
        MediaCache c = new MediaCache(tempDir.resolve("cache"), 200 * MediaCache.MB);
        caches.add(c);
        return c;
    }

    private MediaRelay relay(MediaCache cache) throws IOException {
        MediaRelay r = new MediaRelay(tempDir.resolve("tmp"), id -> true, cache);
        relays.add(r);
        return r;
    }

    private Upstream upstream(byte[] data) throws IOException {
        Upstream u = new Upstream(data);
        upstreams.add(u);
        return u;
    }

    private static byte[] bytes(int size, long seed) {
        byte[] data = new byte[size];
        new Random(seed).nextBytes(data);
        return data;
    }

    @Test
    void tocarGuardaNoCacheLocalEAbreDeNovoUsandoODisco() throws Exception {
        byte[] data = bytes(300_000, 1);
        Upstream up = upstream(data);
        ResolvedStream stream = ResolvedStream.remote(up.url(), null, "Culto", data.length).withCacheKey("vidREL00001@1080");

        MediaCache firstCache = cache();
        MediaRelay first = relay(firstCache);
        RelaySession s1 = first.open(stream);
        assertTrue(s1.awaitReady(3_000));
        assertArrayEquals(data, get(s1.videoUrl(), "bytes=0-").body);
        s1.close();

        CacheEntry e = firstCache.entry("vidREL00001@1080");
        assertNotNull(e, "o que tocou fica no cache local");
        assertTrue(e.complete());
        assertEquals(data.length, e.videoBytes());
        assertEquals("Culto", e.title());
        assertEquals("1080p", e.quality());
        int requests = up.requests.get();
        first.close();

        // "Abrir o app de novo": outro relay, outro MediaCache sobre a mesma pasta.
        MediaCache reopenedCache = cache();
        MediaRelay second = relay(reopenedCache);
        RelaySession s2 = second.open(stream);
        assertTrue(s2.awaitReady(1_500), "abre na hora com o que está no disco");
        assertArrayEquals(data, get(s2.videoUrl(), "bytes=0-").body);
        assertEquals(requests, up.requests.get(), "não baixa nada de novo do servidor");
        assertEquals(data.length, s2.downloadedBytes());
        s2.close();
        CacheEntry again = reopenedCache.entry("vidREL00001@1080");
        assertNotNull(again);
        assertTrue(again.complete());
        assertEquals(2, again.hits(), "duas aberturas do mesmo vídeo (uma em cada sessão do app)");
    }

    @Test
    void preCargaPorTempoDoCacheEAproveitadaPeloRelay() throws Exception {
        byte[] data = bytes(400_000, 2);
        Upstream up = upstream(data);
        ResolvedStream stream = ResolvedStream.remote(up.url(), null, "Pré-carga", data.length).withCacheKey("vidREL00002@720");
        MediaCache c = cache();
        MediaCache.PrefetchResult r = c.prefetch(stream.cacheKey(), "Pré-carga", stream, 100, 10, false,
                MediaCache.PRIORITY_NORMAL, 10_000, () -> false);
        // 400 KB / 100 s = 4 KB/s → 10 s com folga = 50 KB → piso de 2 MB → o arquivo inteiro.
        assertTrue(r.bytes() > 0);
        int afterPrefetch = up.requests.get();

        MediaRelay relay = relay(c);
        RelaySession s = relay.open(stream);
        assertTrue(s.awaitReady(1_500), "a pré-carga do cache deixa o vídeo abrir na hora");
        assertArrayEquals(data, get(s.videoUrl(), "bytes=0-").body);
        assertEquals(afterPrefetch, up.requests.get(), "a pré-carga já tinha o vídeo inteiro");
        s.close();
        assertTrue(c.entry("vidREL00002@720").complete());
    }

    @Test
    void preCargaParcialDoCacheERetomadaPeloRelay() throws Exception {
        byte[] data = bytes(4 * 1024 * 1024, 3);
        Upstream up = upstream(data);
        ResolvedStream stream = ResolvedStream.remote(up.url(), null, "Parcial", data.length).withCacheKey("vidREL00003@1080");
        MediaCache c = cache();
        MediaCache.PrefetchResult r = c.prefetch(stream.cacheKey(), "Parcial", stream, 400, 10, false,
                MediaCache.PRIORITY_NORMAL, 10_000, () -> false);
        assertEquals(2L * MediaCache.MB, r.videoBytes());
        int afterPrefetch = up.requests.get();

        MediaRelay relay = relay(c);
        RelaySession s = relay.open(stream);
        assertTrue(s.awaitReady(1_500));
        assertArrayEquals(data, get(s.videoUrl(), "bytes=0-").body);
        assertEquals(afterPrefetch + 1, up.requests.get(), "só uma requisição: continua da pré-carga");
        assertFalse(up.ranges.contains("bytes=0-"), "não recomeça do zero: " + up.ranges);
        assertTrue(up.ranges.stream().anyMatch(x -> x.startsWith("bytes=2097152-")), "retoma nos 2 MB: " + up.ranges);
        s.close();
        assertTrue(c.entry("vidREL00003@1080").complete(), "ao fechar, o resto baixado completa o cache");
    }

    @Test
    void sessaoComSeekParaOmeioNaoEstragaOCacheCompleto() throws Exception {
        byte[] data = bytes(300_000, 4);
        Upstream up = upstream(data);
        ResolvedStream stream = ResolvedStream.remote(up.url(), null, "Seek", data.length).withCacheKey("vidREL00004@1080");
        MediaCache c = cache();
        c.prefetch(stream.cacheKey(), "Seek", stream, 60, 10, true, MediaCache.PRIORITY_NORMAL, 10_000, () -> false);
        MediaRelay relay = relay(c);
        RelaySession s = relay.open(stream);
        assertTrue(s.awaitReady(1_500));
        assertArrayEquals(java.util.Arrays.copyOfRange(data, 200_000, data.length), get(s.videoUrl(), "bytes=200000-").body);
        s.close();
        CacheEntry e = c.entry("vidREL00004@1080");
        assertNotNull(e);
        assertTrue(e.complete(), "o cache que já estava completo continua completo depois de um seek");
        assertEquals(data.length, e.videoBytes());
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
