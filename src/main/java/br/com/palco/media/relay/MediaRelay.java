package br.com.palco.media.relay;

import br.com.palco.media.ResolvedStream;
import br.com.palco.media.resilience.HostCircuit;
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
    private final BufferStore buffers;
    private final br.com.palco.cache.MediaCache cache;
    /** Disjuntores por servidor de vídeo (Fase D): um servidor que falha seguido descansa por um tempo. */
    private final HostCircuit hostCircuit;
    private final Map<String, RelaySession> sessions = new ConcurrentHashMap<>();
    private final AtomicLong seq = new AtomicLong();
    private final int port;

    public MediaRelay(Path tmpDir) throws IOException {
        this(tmpDir, id -> true);
    }

    /**
     * @param keepBuffer diz se o buffer de um vídeo deve ser guardado ao fechar
     *                   a sessão (o Palco guarda o dos vídeos que estão na Fila)
     */
    public MediaRelay(Path tmpDir, java.util.function.Predicate<String> keepBuffer) throws IOException {
        this(tmpDir, keepBuffer, null);
    }

    /**
     * Relay com o cache local (Fase C) como fonte da verdade: o que já está em
     * disco ({@code <dados do usuário>/cache}) é emprestado para a sessão e
     * devolvido a ele ao fechar — inclusive o que foi baixado durante a
     * reprodução. Sem cache ({@code null}) o relay usa o cache de reprodução
     * antigo em {@code tmp/}.
     */
    public MediaRelay(Path tmpDir, java.util.function.Predicate<String> keepBuffer,
                      br.com.palco.cache.MediaCache cache) throws IOException {
        this(tmpDir, keepBuffer, cache, new HostCircuit());
    }

    /**
     * Relay com disjuntores próprios por servidor de vídeo (Fase D): quando um
     * servidor não entrega os primeiros bytes várias vezes seguidas, o
     * disjuntor dele abre e as próximas aberturas naquele servidor falham na
     * hora com {@link CircuitOpenException} — sem repetir a espera — até o
     * descanso vencer.
     */
    public MediaRelay(Path tmpDir, java.util.function.Predicate<String> keepBuffer,
                      br.com.palco.cache.MediaCache cache, HostCircuit hostCircuit) throws IOException {
        this.cache = cache;
        this.hostCircuit = hostCircuit == null ? new HostCircuit() : hostCircuit;
        this.dir = tmpDir.resolve("relay");
        Files.createDirectories(dir);
        cleanDir(dir);
        this.prefetch = new PrefetchCache(tmpDir, keepBuffer);
        this.buffers = new BufferStore(tmpDir, BufferStore.DEFAULT_MAX_BYTES, keepBuffer);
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

    /** Disjuntores por servidor de vídeo (diagnóstico e testes). */
    public HostCircuit hostCircuit() {
        return hostCircuit;
    }

    /**
     * O servidor de vídeo do link está em descanso (disjuntor aberto): o relay
     * não tenta de novo agora. {@link #retryAfterMs()} diz quanto falta.
     */
    public static final class CircuitOpenException extends RuntimeException {
        private final String host;
        private final int failures;
        private final long retryAfterMs;

        CircuitOpenException(String host, int failures, long retryAfterMs) {
            super("O servidor de vídeo (" + host + ") falhou " + failures
                    + (failures == 1 ? " vez seguida" : " vezes seguidas") + " e está em descanso; nova tentativa em "
                    + Math.max(1, (retryAfterMs + 999) / 1000) + " s.");
            this.host = host;
            this.failures = failures;
            this.retryAfterMs = Math.max(0, retryAfterMs);
        }

        public String host() {
            return host;
        }

        public int failures() {
            return failures;
        }

        public long retryAfterMs() {
            return retryAfterMs;
        }
    }

    /** Buffers guardados dos vídeos da Fila (tocar de novo sem baixar tudo). */
    public BufferStore buffers() {
        return buffers;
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
        // Fase D: servidor de vídeo em descanso (disjuntor aberto) falha na hora,
        // sem abrir buffer nem repetir a espera de rede.
        if (!hostCircuit.allows(videoUrls.get(0))) {
            String host = HostCircuit.hostOf(videoUrls.get(0));
            throw new CircuitOpenException(host, hostCircuit.failures(videoUrls.get(0)),
                    hostCircuit.retryAfterMs(videoUrls.get(0)));
        }
        String cacheKey = stream.cacheKey();
        Path seedVideo = null;
        Path seedAudio = null;
        long knownVideoTotal = stream.totalBytes();
        long knownAudioTotal = 0;
        br.com.palco.cache.MediaCache.Lease lease = null;
        if (cacheKey != null && cache != null) {
            // Fase C: o cache local (disco) é a fonte da verdade. O que houver
            // guardado para este formato vira o começo do buffer da sessão e
            // volta para o cache (com o que for baixado) quando ela fechar.
            lease = cache.lease(cacheKey);
            if (lease != null) {
                lease.expectAudio(!audioUrls.isEmpty())
                        .describe(br.com.palco.cache.MediaCache.videoIdOf(cacheKey), stream.title(),
                                br.com.palco.cache.MediaCache.qualityOf(cacheKey));
                seedVideo = lease.video();
                seedAudio = lease.audio();
                if (knownVideoTotal <= 0 && lease.totalVideo() > 0) {
                    knownVideoTotal = lease.totalVideo();
                }
                if (lease.totalAudio() > 0) {
                    knownAudioTotal = lease.totalAudio();
                }
            }
        } else if (cacheKey != null) {
            // 1) O buffer guardado de quando o vídeo tocou antes (pode estar
            //    inteiro): é o que deixa o mesmo vídeo abrir sem baixar tudo de novo.
            // 2) A pré-carga dos primeiros bytes (item da fila ainda não tocado).
            // Fica o maior dos dois.
            BufferStore.Saved savedVideo = buffers.take(cacheKey, "v", knownVideoTotal);
            Path prefVideo = prefetch.take(cacheKey + "|v", stream.totalBytes());
            if (savedVideo != null && (prefVideo == null || sizeOf(savedVideo.file()) >= sizeOf(prefVideo))) {
                seedVideo = savedVideo.file();
                if (savedVideo.total() > 0) {
                    knownVideoTotal = savedVideo.total();
                }
                discard(prefVideo);
            } else {
                seedVideo = prefVideo;
                discard(savedVideo == null ? null : savedVideo.file());
            }
            if (!audioUrls.isEmpty()) {
                BufferStore.Saved savedAudio = buffers.take(cacheKey, "a", 0);
                Path prefAudio = prefetch.take(cacheKey + "|a", stream.totalBytes());
                if (savedAudio != null && (prefAudio == null || sizeOf(savedAudio.file()) >= sizeOf(prefAudio))) {
                    seedAudio = savedAudio.file();
                    if (savedAudio.total() > 0) {
                        knownAudioTotal = savedAudio.total();
                    }
                    discard(prefAudio);
                } else {
                    seedAudio = prefAudio;
                    discard(savedAudio == null ? null : savedAudio.file());
                }
            }
        }
        String id = Long.toString(seq.incrementAndGet(), 36);
        String prefix = "http://127.0.0.1:" + port + "/r/" + id + "/";
        Map<String, String> videoHeaders = headersFor(stream, false);
        Map<String, String> audioHeaders = headersFor(stream, true);
        RelayTrack video = null;
        try {
            video = new RelayTrack("vídeo", false, videoUrls, videoHeaders,
                    dir.resolve(id + "-v.bin"), recovery, seedVideo, knownVideoTotal);
            video.setCircuit(hostCircuit);
            RelayTrack audio = null;
            if (!audioUrls.isEmpty()) {
                try {
                    audio = new RelayTrack("áudio", true, audioUrls, audioHeaders,
                            dir.resolve(id + "-a.bin"), recovery, seedAudio, knownAudioTotal);
                } catch (IOException e) {
                    video.close();
                    throw e;
                }
                audio.setCircuit(hostCircuit);
            }
            RelaySession session = new RelaySession(id, prefix + "v", video, audio == null ? null : prefix + "a", audio,
                    () -> sessions.remove(id), cacheKey, buffers, lease);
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

    /**
     * Cabeçalhos HTTP que o relay (e a pré-carga) mandam ao servidor de vídeo
     * para uma faixa: os mesmos que o yt-dlp usou para gerar o link
     * ({@code http_headers} do formato — User-Agent do cliente do YouTube,
     * Accept-Language, cabeçalhos do cliente…). Quando o stream não trouxe
     * cabeçalhos (ou não trouxe User-Agent/Referer), completa com os padrão de
     * navegador de computador, que era o comportamento antigo.
     */
    public static Map<String, String> headersFor(ResolvedStream stream, boolean audio) {
        Map<String, String> out = new java.util.LinkedHashMap<>();
        Map<String, String> source = audio && stream != null && !stream.audioHeaders().isEmpty()
                ? stream.audioHeaders()
                : (stream == null ? Map.<String, String>of() : stream.mediaHeaders());
        out.putAll(source);
        boolean hasUa = false;
        boolean hasReferer = false;
        for (String name : out.keySet()) {
            if ("user-agent".equalsIgnoreCase(name)) {
                hasUa = true;
            } else if ("referer".equalsIgnoreCase(name)) {
                hasReferer = true;
            }
        }
        if (!hasUa) {
            out.put("User-Agent", BROWSER_USER_AGENT);
        }
        if (!hasReferer) {
            out.put("Referer", YOUTUBE_REFERRER);
        }
        return java.util.Collections.unmodifiableMap(out);
    }

    private static long sizeOf(Path p) {
        try {
            return p == null ? -1 : Files.size(p);
        } catch (IOException e) {
            return -1;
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
        // Síncrono: cada sessão fecha a faixa e entrega o arquivo ao BufferStore
        // (vídeos que continuam na Fila) antes de a pasta do relay ser limpa.
        for (RelaySession s : sessions.values()) {
            try {
                s.close();
            } catch (RuntimeException ignored) {
            }
        }
        sessions.clear();
        server.stop(0);
        executor.shutdownNow();
        prefetch.close();
        cleanDir(dir);
    }
}
