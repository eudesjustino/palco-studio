package br.com.palco.api;

import br.com.palco.core.AppInfo;
import br.com.palco.domain.Video;
import br.com.palco.download.DownloadService;
import br.com.palco.download.DownloadStore;
import br.com.palco.media.PlaybackService;
import br.com.palco.media.YtDlpStreamResolver;
import br.com.palco.playlist.PlaylistService;
import br.com.palco.thumbnail.ThumbnailService;
import br.com.palco.ytdlp.YouTubeLinks;
import br.com.palco.ytdlp.YouTubeMetadata;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import javafx.application.Platform;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

/**
 * Pequeno servidor HTTP local (somente 127.0.0.1) que o plugin do navegador
 * usa para conversar com o Palco Studio: consultar a fila, adicionar o vídeo
 * que está aberto no YouTube e remover itens.
 *
 * <p>Rotas (versão 1):</p>
 * <ul>
 *   <li>{@code GET  /api/v1/ping} — confirma que o app está aberto e informa a versão.</li>
 *   <li>{@code GET  /api/v1/queue} — lista a fila (itens com {@code local:true} são arquivos do computador).</li>
 *   <li>{@code POST /api/v1/queue} — corpo JSON {@code {"url":"..."} } ou {@code {"videoId":"..."} },
 *       opcionalmente {@code "title"} (título personalizado do item).</li>
 *   <li>{@code DELETE /api/v1/queue/{videoId}} (ou {@code /api/v1/queue?id=...}) — remove o item e,
 *       como na tela Fila, apaga o arquivo baixado se houver.</li>
 * </ul>
 *
 * <p>Nada é aceito de páginas da internet: só extensões de navegador
 * ({@code chrome-extension://...}) e programas locais (sem cabeçalho Origin).</p>
 */
public final class LocalApiServer implements AutoCloseable {
    public static final int DEFAULT_PORT = 47810;
    /** Quantas portas consecutivas são tentadas quando a preferida está ocupada. */
    private static final int PORT_ATTEMPTS = 10;
    private static final int MAX_BODY_BYTES = 64 * 1024;
    private static final String API_PREFIX = "/api/v1";

    private final PlaylistService playlist;
    private final DownloadStore downloads;
    private final DownloadService downloadService;
    private final YtDlpStreamResolver streamResolver;
    private final PlaybackService playback;
    private final ThumbnailService thumbnails;
    private final ObjectMapper mapper;
    private volatile Consumer<String> notifier = message -> { };

    private volatile HttpServer server;
    private volatile java.util.concurrent.ExecutorService executor;
    private volatile int port = -1;
    private volatile String lastError = "";

    public LocalApiServer(PlaylistService playlist, DownloadStore downloads, DownloadService downloadService,
                          YtDlpStreamResolver streamResolver, PlaybackService playback, ThumbnailService thumbnails,
                          ObjectMapper mapper) {
        this.playlist = playlist;
        this.downloads = downloads;
        this.downloadService = downloadService;
        this.streamResolver = streamResolver;
        this.playback = playback;
        this.thumbnails = thumbnails;
        this.mapper = mapper;
    }

    /** Avisos para a interface (ex.: "Adicionado à fila pelo plugin: ..."). */
    public void setNotifier(Consumer<String> notifier) {
        this.notifier = notifier == null ? message -> { } : notifier;
    }

    public boolean running() {
        return server != null;
    }

    public int port() {
        return port;
    }

    public String lastError() {
        return lastError;
    }

    /**
     * Sobe o servidor na primeira porta livre a partir de {@code preferredPort}
     * (a porta preferida e as 9 seguintes). Devolve a porta em uso, ou -1 se
     * nenhuma pôde ser aberta.
     */
    public synchronized int start(int preferredPort) {
        stop();
        int base = Math.max(1024, Math.min(65535, preferredPort));
        lastError = "";
        for (int i = 0; i < PORT_ATTEMPTS; i++) {
            int candidate = base + i;
            if (candidate > 65535) {
                break;
            }
            try {
                HttpServer created = HttpServer.create(new InetSocketAddress("127.0.0.1", candidate), 0);
                created.createContext("/", this::handle);
                executor = Executors.newVirtualThreadPerTaskExecutor();
                created.setExecutor(executor);
                created.start();
                server = created;
                port = candidate;
                System.out.println("[Palco] API do plugin em http://127.0.0.1:" + candidate);
                return candidate;
            } catch (IOException e) {
                lastError = e.getMessage() == null ? e.toString() : e.getMessage();
            }
        }
        System.err.println("[Palco] Não foi possível abrir a porta do plugin (tentadas " + base + " a "
                + (base + PORT_ATTEMPTS - 1) + "): " + lastError);
        return -1;
    }

    /** Liga/desliga o servidor conforme as configurações; reinicia se a porta mudou. */
    public synchronized void apply(boolean enabled, int preferredPort) {
        if (!enabled) {
            if (running()) {
                System.out.println("[Palco] API do plugin desativada nas configurações.");
            }
            stop();
            return;
        }
        if (running() && port == preferredPort) {
            return;
        }
        start(preferredPort);
    }

    public synchronized void stop() {
        if (server != null) {
            try {
                server.stop(0);
            } catch (RuntimeException ignored) {
                // encerramento best-effort
            }
            server = null;
            port = -1;
        }
        if (executor != null) {
            executor.shutdownNow();
            executor = null;
        }
    }

    @Override
    public void close() {
        stop();
    }

    // ------------------------------------------------------------ HTTP

    private void handle(HttpExchange exchange) {
        try {
            String origin = exchange.getRequestHeaders().getFirst("Origin");
            if (!isAllowedOrigin(origin)) {
                respond(exchange, 403, error("forbidden_origin"));
                return;
            }
            if (origin != null) {
                exchange.getResponseHeaders().set("Access-Control-Allow-Origin", origin);
                exchange.getResponseHeaders().set("Vary", "Origin");
            }
            exchange.getResponseHeaders().set("Access-Control-Allow-Methods", "GET, POST, DELETE, OPTIONS");
            exchange.getResponseHeaders().set("Access-Control-Allow-Headers", "Content-Type, X-Palco-Client");
            exchange.getResponseHeaders().set("Access-Control-Max-Age", "600");
            // Chrome pede permissão extra para extensões falarem com 127.0.0.1 (Private Network Access).
            if ("true".equalsIgnoreCase(exchange.getRequestHeaders().getFirst("Access-Control-Request-Private-Network"))) {
                exchange.getResponseHeaders().set("Access-Control-Allow-Private-Network", "true");
            }
            String method = exchange.getRequestMethod().toUpperCase(Locale.ROOT);
            if ("OPTIONS".equals(method)) {
                exchange.sendResponseHeaders(204, -1);
                return;
            }
            route(exchange, method);
        } catch (Exception e) {
            try {
                respond(exchange, 500, error("internal_error: " + (e.getMessage() == null ? e.toString() : e.getMessage())));
            } catch (IOException ignored) {
                // conexão já fechada
            }
        } finally {
            exchange.close();
        }
    }

    private void route(HttpExchange exchange, String method) throws Exception {
        String path = exchange.getRequestURI().getPath();
        if (path == null || path.isEmpty()) {
            path = "/";
        }
        if (path.length() > 1 && path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }
        if ((API_PREFIX + "/ping").equals(path)) {
            if (!"GET".equals(method)) {
                respond(exchange, 405, error("method_not_allowed"));
                return;
            }
            ping(exchange);
            return;
        }
        if ((API_PREFIX + "/queue").equals(path)) {
            switch (method) {
                case "GET" -> listQueue(exchange);
                case "POST" -> addToQueue(exchange);
                case "DELETE" -> {
                    String id = queryParam(exchange, "id");
                    if (id == null || id.isBlank()) {
                        respond(exchange, 400, error("missing_id"));
                    } else {
                        removeFromQueue(exchange, id);
                    }
                }
                default -> respond(exchange, 405, error("method_not_allowed"));
            }
            return;
        }
        String queuePrefix = API_PREFIX + "/queue/";
        if (path.startsWith(queuePrefix)) {
            if (!"DELETE".equals(method)) {
                respond(exchange, 405, error("method_not_allowed"));
                return;
            }
            String id = URLDecoder.decode(path.substring(queuePrefix.length()), StandardCharsets.UTF_8);
            removeFromQueue(exchange, id);
            return;
        }
        respond(exchange, 404, error("not_found"));
    }

    private void ping(HttpExchange exchange) throws IOException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", true);
        body.put("app", AppInfo.NAME);
        body.put("version", AppInfo.VERSION);
        body.put("api", 1);
        body.put("port", port);
        int[] counts = onFx(() -> {
            int youtube = 0;
            for (Video video : playlist.items()) {
                if (!video.isLocalFile()) {
                    youtube++;
                }
            }
            return new int[]{playlist.items().size(), youtube};
        });
        body.put("queue", counts[0]);
        body.put("youtube", counts[1]);
        respond(exchange, 200, body);
    }

    private void listQueue(HttpExchange exchange) throws IOException {
        List<Map<String, Object>> items = onFx(() -> {
            List<Map<String, Object>> list = new ArrayList<>();
            for (Video video : playlist.items()) {
                list.add(itemJson(video));
            }
            return list;
        });
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", true);
        body.put("app", AppInfo.NAME);
        body.put("version", AppInfo.VERSION);
        body.put("items", items);
        respond(exchange, 200, body);
    }

    private void addToQueue(HttpExchange exchange) throws IOException {
        String contentType = exchange.getRequestHeaders().getFirst("Content-Type");
        if (contentType == null || !contentType.toLowerCase(Locale.ROOT).startsWith("application/json")) {
            respond(exchange, 415, error("expected_application_json"));
            return;
        }
        String raw = readBody(exchange);
        JsonNode json;
        try {
            json = mapper.readTree(raw == null ? "" : raw);
        } catch (IOException e) {
            respond(exchange, 400, error("invalid_json"));
            return;
        }
        if (json == null || !json.isObject()) {
            respond(exchange, 400, error("invalid_json"));
            return;
        }
        String input = firstNonBlank(json.path("url").asText(""), json.path("videoId").asText(""),
                json.path("link").asText(""));
        Optional<String> parsed = YouTubeLinks.extractVideoId(input);
        if (parsed.isEmpty()) {
            respond(exchange, 400, error("invalid_youtube_url"));
            return;
        }
        String videoId = parsed.get();
        String customTitle = firstNonBlank(json.path("title").asText(""), json.path("label").asText("")).trim();

        Video existing = onFx(() -> {
            int index = playlist.indexOf(videoId);
            return index >= 0 ? playlist.items().get(index) : null;
        });
        if (existing != null) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("ok", true);
            body.put("added", false);
            body.put("already", true);
            body.put("item", onFx(() -> itemJson(existing)));
            respond(exchange, 200, body);
            return;
        }

        // Título e canal vêm do oEmbed do YouTube (rápido, sem yt-dlp). Sem resposta,
        // o item entra com o título mínimo e a miniatura — o operador pode renomear depois.
        Video video = YouTubeMetadata.quickFetchOrFallback(mapper, videoId);
        video.label = customTitle;

        boolean added = onFx(() -> playlist.add(video));
        if (!added) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("ok", true);
            body.put("added", false);
            body.put("already", true);
            body.put("item", onFx(() -> itemJson(video)));
            respond(exchange, 200, body);
            return;
        }
        try {
            thumbnails.load(video, image -> { });
        } catch (RuntimeException ignored) {
            // miniatura é opcional
        }
        notify("Adicionado à fila pelo plugin: " + video.displayTitle());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", true);
        body.put("added", true);
        body.put("item", onFx(() -> itemJson(video)));
        respond(exchange, 201, body);
    }

    private void removeFromQueue(HttpExchange exchange, String id) throws IOException {
        Map<String, Object> result = onFx(() -> {
            int index = playlist.indexOf(id);
            if (index < 0) {
                return null;
            }
            Video video = playlist.items().get(index);
            if (index == playlist.currentIndex() && playback.showActiveProperty().get()) {
                playback.showStop();
            }
            boolean wasDownloading = downloadService.isDownloading(video.id);
            boolean hadDownload = downloads.isDownloaded(video.id);
            if (wasDownloading) {
                downloadService.cancel(video.id);
            }
            playlist.remove(index);
            if (hadDownload) {
                // Mesma regra da tela Fila: remover o item apaga o arquivo baixado.
                downloads.remove(video.id, true);
                streamResolver.invalidate(video.id);
            }
            Map<String, Object> removed = new LinkedHashMap<>();
            removed.put("video", video);
            removed.put("downloaded", hadDownload);
            removed.put("downloading", wasDownloading);
            return removed;
        });
        if (result == null) {
            respond(exchange, 404, error("not_in_queue"));
            return;
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> removed = (Map<String, Object>) result;
        Video video = (Video) removed.get("video");
        boolean deletedFile = Boolean.TRUE.equals(removed.get("downloaded"));
        notify("Removido da fila pelo plugin: " + video.displayTitle()
                + (deletedFile ? " (arquivo baixado apagado)" : ""));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", true);
        body.put("removed", true);
        body.put("deletedFile", deletedFile);
        body.put("item", itemJson(video));
        respond(exchange, 200, body);
    }

    /** Representação JSON de um item da fila (usada pelo plugin e por diagnósticos). */
    private Map<String, Object> itemJson(Video video) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", video.id);
        item.put("title", video.title == null ? "" : video.title);
        item.put("label", video.label == null ? "" : video.label);
        item.put("displayTitle", video.displayTitle());
        item.put("channel", video.channel == null ? "" : video.channel);
        item.put("durationSeconds", video.durationSeconds);
        item.put("url", video.watchUrl());
        item.put("thumbnailUrl", video.thumbnailUrl == null ? "" : video.thumbnailUrl);
        item.put("live", video.live);
        item.put("local", video.isLocalFile());
        item.put("downloaded", !video.isLocalFile() && downloads.isDownloaded(video.id));
        return item;
    }

    private void notify(String message) {
        try {
            notifier.accept(message);
        } catch (RuntimeException ignored) {
            // aviso é opcional
        }
    }

    // ------------------------------------------------------------ utilidades

    /**
     * Só extensões de navegador e programas locais podem conversar com o app.
     * Requisições sem Origin (curl, testes, o próprio plugin em segundo plano)
     * são locais e passam; páginas da internet (https://...) são recusadas.
     */
    static boolean isAllowedOrigin(String origin) {
        if (origin == null || origin.isBlank()) {
            return true;
        }
        String value = origin.toLowerCase(Locale.ROOT);
        return value.startsWith("chrome-extension://")
                || value.startsWith("moz-extension://")
                || value.startsWith("safari-web-extension://")
                || value.equals("http://127.0.0.1")
                || value.startsWith("http://127.0.0.1:")
                || value.equals("http://localhost")
                || value.startsWith("http://localhost:");
    }

    private <T> T onFx(Callable<T> action) throws IOException {
        if (Platform.isFxApplicationThread()) {
            try {
                return action.call();
            } catch (Exception e) {
                throw new IOException(e);
            }
        }
        CompletableFuture<T> future = new CompletableFuture<>();
        try {
            Platform.runLater(() -> {
                try {
                    future.complete(action.call());
                } catch (Throwable t) {
                    future.completeExceptionally(t);
                }
            });
        } catch (IllegalStateException e) {
            throw new IOException("JavaFX indisponível", e);
        }
        try {
            return future.get(15, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrompido", e);
        } catch (ExecutionException e) {
            throw new IOException(e.getCause() == null ? e.toString() : e.getCause().toString(), e.getCause());
        } catch (TimeoutException e) {
            throw new IOException("tempo esgotado aguardando a interface", e);
        }
    }

    private String readBody(HttpExchange exchange) throws IOException {
        try (InputStream in = exchange.getRequestBody()) {
            byte[] bytes = in.readNBytes(MAX_BODY_BYTES);
            return new String(bytes, StandardCharsets.UTF_8);
        }
    }

    private static String queryParam(HttpExchange exchange, String name) {
        String query = exchange.getRequestURI().getRawQuery();
        if (query == null || query.isEmpty()) {
            return null;
        }
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            String key = eq >= 0 ? pair.substring(0, eq) : pair;
            if (key.equals(name)) {
                String value = eq >= 0 ? pair.substring(eq + 1) : "";
                return URLDecoder.decode(value, StandardCharsets.UTF_8);
            }
        }
        return null;
    }

    private void respond(HttpExchange exchange, int status, Object body) throws IOException {
        byte[] bytes = mapper.writeValueAsBytes(body);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static Map<String, Object> error(String code) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", false);
        body.put("error", code);
        return body;
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return "";
    }
}
