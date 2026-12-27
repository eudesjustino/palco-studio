package br.com.palco.media.relay;

import br.com.palco.media.ResolvedStream;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

/**
 * Servidor HTTP local (somente 127.0.0.1, porta efêmera) que entrega ao VLC o
 * vídeo baixado pelo próprio app.
 *
 * <p>O VLC deixa de conversar com o YouTube: ele abre
 * {@code http://127.0.0.1:<porta>/r/<sessão>/v} (e {@code /a} para o áudio
 * DASH) e lê como se fosse um arquivo local. Quem baixa é o {@link RelayTrack},
 * com retomada automática, início pelos primeiros bytes e seek que reinicia o
 * download no ponto pedido.</p>
 *
 * <p>O cache de cada faixa fica em {@code <appHome>/tmp/relay} e é apagado ao
 * abrir e ao fechar o app (e ao fechar cada sessão). A pré-carga do próximo
 * item da fila fica em {@code <appHome>/tmp/prefetch} (ver {@link PrefetchCache}).</p>
 */
public final class MediaRelay implements AutoCloseable {
    /** User-Agent de navegador usado nas requisições ao servidor de vídeo do YouTube. */
    public static final String BROWSER_USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
    /** Referer exigido pelo googlevideo em alguns formatos. */
    public static final String YOUTUBE_REFERRER = "https://www.youtube.com/";

    private final Path dir;
    private final HttpServer server;
    private final ExecutorService executor;
    private final PrefetchCache prefetch;
    private final Map<String, RelaySession> sessions = new ConcurrentHashMap<>();
    private final AtomicLong seq = new AtomicLong();
    private final int port;

    public MediaRelay(Path tmpDir) throws IOException {
        this.dir = tmpDir.resolve("relay");
        Files.createDirectories(dir);
        cleanDir(dir);
        this.prefetch = new PrefetchCache(tmpDir);
        this.server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        this.server.createContext("/r/", this::handle);
        this.executor = Executors.newVirtualThreadPerTaskExecutor();
        this.server.setExecutor(executor);
        this.server.start();
        this.port = server.getAddress().getPort();
    }

    public int port() {
        return port;
    }

    /** Pré-carga do próximo item da fila (primeiros bytes já em disco). */
    public PrefetchCache prefetch() {
        return prefetch;
    }

    /**
     * Abre uma sessão para um stream remoto. Devolve imediatamente; o download
     * começa em segundo plano e o VLC pode abrir as URLs na hora (o relay
     * segura a resposta até os bytes chegarem).
     */
    public RelaySession open(ResolvedStream stream) {
        return open(stream, null);
    }

    /**
     * Igual a {@link #open(ResolvedStream)}, mas com {@code recovery}: quando o
     * servidor recusar o link no meio da reprodução (URL expirada), as faixas
     * pedem endereços novos ao recovery e continuam do mesmo ponto.
     */
    public RelaySession open(ResolvedStream stream, TrackRecovery recovery) {
        if (stream == null || stream.local() || stream.mediaUrl() == null || stream.mediaUrl().isBlank()) {
            throw new IllegalArgumentException("stream remoto esperado");
        }
        List<String> videoUrls = RelayTrack.candidatesFor(stream, false);
        if (videoUrls.isEmpty()) {
            throw new IllegalArgumentException("stream remoto sem endereço de vídeo");
        }
        List<String> audioUrls = stream.hasAudio() ? RelayTrack.candidatesFor(stream, true) : List.of();
        String cacheKey = stream.cacheKey();
        Path seedVideo = null;
        Path seedAudio = null;
        if (cacheKey != null) {
            // Aproveita os primeiros bytes que já foram baixados enquanto o item
            // anterior tocava (pré-carga do próximo item da fila).
            seedVideo = prefetch.take(cacheKey + "|v", stream.totalBytes());
            if (!audioUrls.isEmpty()) {
                seedAudio = prefetch.take(cacheKey + "|a", stream.totalBytes());
            }
        }
        String id = Long.toString(seq.incrementAndGet(), 36);
        String prefix = "http://127.0.0.1:" + port + "/r/" + id + "/";
        RelayTrack video = null;
        try {
            video = new RelayTrack("vídeo", false, videoUrls, BROWSER_USER_AGENT, YOUTUBE_REFERRER,
                    dir.resolve(id + "-v.bin"), recovery, seedVideo, stream.totalBytes());
            RelayTrack audio = null;
            if (!audioUrls.isEmpty()) {
                try {
                    audio = new RelayTrack("áudio", true, audioUrls, BROWSER_USER_AGENT, YOUTUBE_REFERRER,
                            dir.resolve(id + "-a.bin"), recovery, seedAudio, 0);
                } catch (IOException e) {
                    video.close();
                    throw e;
                }
            }
            RelaySession session = new RelaySession(id, prefix + "v", video, audio == null ? null : prefix + "a", audio,
                    () -> sessions.remove(id));
            sessions.put(id, session);
            return session;
        } catch (IOException e) {
            if (video != null) {
                video.close();
            }
            discard(seedVideo);
            discard(seedAudio);
            throw new IllegalStateException("Não foi possível abrir o buffer local: " + e.getMessage(), e);
        }
    }

    private static void discard(Path seed) {
        if (seed == null) {
            return;
        }
        try {
            Files.deleteIfExists(seed);
        } catch (IOException ignored) {
        }
    }

    private void handle(HttpExchange ex) {
        try {
            String path = ex.getRequestURI().getPath();
            // /r/<id>/v ou /r/<id>/a
            String rest = path.startsWith("/r/") ? path.substring(3) : "";
            int slash = rest.indexOf('/');
            if (slash <= 0) {
                ex.sendResponseHeaders(404, -1);
                return;
            }
            String id = rest.substring(0, slash);
            String track = rest.substring(slash + 1);
            RelaySession session = sessions.get(id);
            if (session == null) {
                ex.sendResponseHeaders(404, -1);
                return;
            }
            RelayTrack t = "a".equals(track) ? session.audioTrack() : session.videoTrack();
            if (t == null) {
                ex.sendResponseHeaders(404, -1);
                return;
            }
            t.serve(ex);
        } catch (Throwable t) {
            try {
                ex.close();
            } catch (RuntimeException ignored) {
            }
        }
    }

    private static void cleanDir(Path dir) {
        try (Stream<Path> list = Files.list(dir)) {
            list.forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                }
            });
        } catch (IOException ignored) {
        }
    }

    @Override
    public void close() {
        for (RelaySession s : sessions.values()) {
            s.closeAsync();
        }
        sessions.clear();
        server.stop(0);
        executor.shutdownNow();
        prefetch.close();
        cleanDir(dir);
    }
}
