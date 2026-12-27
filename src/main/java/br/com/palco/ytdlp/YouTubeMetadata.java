package br.com.palco.ytdlp;

import br.com.palco.core.ProcessResult;
import br.com.palco.domain.Video;
import br.com.palco.core.Net;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Busca título, canal, duração e visualizações de um vídeo específico do
 * YouTube (usado quando o operador adiciona um link direto à fila). Se o
 * YouTube não responder, devolve um vídeo com a miniatura e o link, o que
 * ainda permite exibi-lo normalmente.
 */
public final class YouTubeMetadata {
    private static final Duration TIMEOUT = Duration.ofSeconds(25);
    private static final Duration QUICK_TIMEOUT = Duration.ofSeconds(6);
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    private YouTubeMetadata() {
    }

    /**
     * Busca rápida de título e canal pelo oEmbed público do YouTube (sem yt-dlp,
     * sem chave e sem cookies — responde em décimos de segundo). Usada pelo
     * plugin do navegador, que precisa devolver o item à fila imediatamente.
     * Não traz duração nem visualizações; se o vídeo não permitir oEmbed,
     * devolve vazio.
     */
    public static Optional<Video> quickFetch(ObjectMapper mapper, String videoId) {
        String watch = YouTubeLinks.watchUrl(videoId);
        String endpoint = "https://www.youtube.com/oembed?url=" + URLEncoder.encode(watch, StandardCharsets.UTF_8)
                + "&format=json";
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(endpoint))
                    .timeout(QUICK_TIMEOUT)
                    .header("Accept", "application/json")
                    .GET()
                    .build();
            HttpResponse<String> response = Net.send(HTTP, request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() == 200) {
                JsonNode root = mapper.readTree(response.body());
                String title = root.path("title").asText("").trim();
                String channel = root.path("author_name").asText("").trim();
                if (!title.isBlank()) {
                    return Optional.of(new Video(videoId, title, channel.isBlank() ? "YouTube" : channel, -1, null,
                            YouTubeLinks.thumbnailUrl(videoId), watch, false));
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException ignored) {
            // sem oEmbed: quem chamou decide o que fazer (normalmente usa o vídeo mínimo)
        }
        return Optional.empty();
    }

    /** Como {@link #quickFetch}, mas nunca falha: sem resposta, devolve o vídeo mínimo com miniatura e link. */
    public static Video quickFetchOrFallback(ObjectMapper mapper, String videoId) {
        return quickFetch(mapper, videoId).orElseGet(() -> fallback(videoId));
    }

    public static Video fetch(YtDlp ytDlp, ObjectMapper mapper, String videoId) {
        String url = YouTubeLinks.watchUrl(videoId);
        List<String> args = new ArrayList<>();
        args.add("--dump-single-json");
        args.add("--no-playlist");
        args.add("--no-warnings");
        args.add("--skip-download");
        args.add("--socket-timeout");
        args.add("10");
        args.addAll(ytDlp.authOptions());
        args.add(url);
        try {
            ProcessResult result = ytDlp.run(args, TIMEOUT);
            if (result.ok()) {
                JsonNode root = mapper.readTree(result.stdout());
                String title = root.path("title").asText("");
                if (!title.isBlank()) {
                    String channel = firstNonBlank(
                            root.path("channel").asText(""),
                            root.path("uploader").asText(""),
                            root.path("creator").asText("")
                    );
                    long duration = root.path("duration").isNumber() ? root.path("duration").asLong(-1) : -1;
                    Long views = root.path("view_count").isNumber() ? root.path("view_count").asLong() : null;
                    String liveStatus = root.path("live_status").asText("");
                    boolean live = "is_live".equalsIgnoreCase(liveStatus);
                    return new Video(videoId, title, channel, duration, views,
                            YouTubeLinks.thumbnailUrl(videoId), url, live);
                }
            }
        } catch (IOException | RuntimeException ignored) {
            // cai no vídeo mínimo com miniatura e link
        }
        return fallback(videoId);
    }

    public static Video fallback(String videoId) {
        return new Video(videoId, "Vídeo do YouTube (" + videoId + ")", "YouTube", -1, null,
                YouTubeLinks.thumbnailUrl(videoId), YouTubeLinks.watchUrl(videoId), false);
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
