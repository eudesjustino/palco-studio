package br.com.palco.search;

import br.com.palco.domain.Video;
import br.com.palco.core.Net;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Busca diretamente na API interna do YouTube (InnerTube), sem iniciar o
 * yt-dlp. É o mesmo endpoint que a página do YouTube usa: responde em menos de
 * um segundo e devolve o token de continuação para a página seguinte.
 *
 * Se a API falhar (sem internet, mudança de formato, bloqueio), o provedor
 * cai automaticamente para o {@link YtDlpSearchProvider}.
 */
public final class InnerTubeSearchProvider implements SearchProvider {
    private static final String SEARCH_URL = "https://www.youtube.com/youtubei/v1/search?prettyPrint=false";
    private static final String CLIENT_VERSION = "2.20240726.00.00";
    private static final String USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36";
    private static final Pattern VIDEO_ID = Pattern.compile("[A-Za-z0-9_-]{11}");
    private static final Pattern NUMBER = Pattern.compile("(\\d[\\d.,]*)");
    private static final Duration TIMEOUT = Duration.ofSeconds(8);

    private final HttpClient http;
    private final ObjectMapper mapper;
    private final SearchProvider fallback;
    /** Corrente de continuação de cada consulta (o app pede as páginas em sequência). */
    private final Map<String, Chain> chains = Collections.synchronizedMap(
            new LinkedHashMap<>(8, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Chain> eldest) {
                    return size() > 8;
                }
            });

    private static final class Chain {
        final List<String> tokens = new ArrayList<>();
        int consumed;
    }

    public InnerTubeSearchProvider(ObjectMapper mapper, SearchProvider fallback) {
        this.mapper = mapper;
        this.fallback = fallback;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(4))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
    }

    @Override
    public String name() {
        return "YouTube";
    }

    /** Abre a conexão com o YouTube antes da primeira busca (aquece TLS/DNS). */
    public void warmUp() {
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create("https://www.youtube.com/"))
                    .timeout(Duration.ofSeconds(5))
                    .header("User-Agent", USER_AGENT)
                    .GET()
                    .build();
            http.send(request, HttpResponse.BodyHandlers.discarding());
        } catch (Exception ignored) {
        }
    }

    @Override
    public List<Video> search(String query, int startIndex, int limit) {
        return searchPage(query, startIndex, limit).videos();
    }

    @Override
    public SearchPage searchPage(String query, int startIndex, int limit) {
        int pageSize = Math.max(1, limit);
        String key = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        try {
            if (startIndex <= 1) {
                return firstPage(key, query.trim(), pageSize);
            }
            Chain chain = chains.get(key);
            String token = null;
            if (chain != null) {
                synchronized (chain) {
                    if (chain.consumed < chain.tokens.size()) {
                        token = chain.tokens.get(chain.consumed);
                    }
                }
            }
            if (token == null) {
                return fallback.searchPage(query, startIndex, limit);
            }
            return continuationPage(key, chain, token, pageSize);
        } catch (Exception e) {
            return fallback.searchPage(query, startIndex, limit);
        }
    }

    private SearchPage firstPage(String key, String query, int pageSize) throws IOException, InterruptedException {
        ObjectNode body = mapper.createObjectNode();
        body.set("context", context());
        body.put("query", query);
        JsonNode root = post(body);
        List<Video> videos = new ArrayList<>();
        String token = null;
        JsonNode contents = root.path("contents").path("twoColumnSearchResultsRenderer")
                .path("primaryContents").path("sectionListRenderer").path("contents");
        List<String> tokens = new ArrayList<>();
        for (JsonNode item : contents) {
            collectVideos(item, videos);
            String next = continuationToken(item);
            if (next != null) {
                tokens.add(next);
            }
        }
        token = tokens.isEmpty() ? null : tokens.get(tokens.size() - 1);
        if (videos.isEmpty() && token == null) {
            // Formato inesperado: deixa o yt-dlp tentar.
            return fallback.searchPage(query, 1, pageSize);
        }
        Chain chain = new Chain();
        if (token != null) {
            chain.tokens.add(token);
        }
        chains.put(key, chain);
        List<Video> page = videos.size() > pageSize ? new ArrayList<>(videos.subList(0, pageSize)) : videos;
        return new SearchPage(page, token != null);
    }

    private SearchPage continuationPage(String key, Chain chain, String token, int pageSize)
            throws IOException, InterruptedException {
        List<Video> videos = new ArrayList<>();
        String current = token;
        String next = null;
        for (int round = 0; round < 3 && videos.size() < pageSize && current != null; round++) {
            ObjectNode body = mapper.createObjectNode();
            body.set("context", context());
            body.put("continuation", current);
            JsonNode root = post(body);
            next = null;
            for (JsonNode command : root.path("onResponseReceivedCommands")) {
                JsonNode items = command.path("appendContinuationItemsAction").path("continuationItems");
                for (JsonNode item : items) {
                    collectVideos(item, videos);
                    String t = continuationToken(item);
                    if (t != null) {
                        next = t;
                    }
                }
            }
            current = next;
        }
        synchronized (chain) {
            chain.consumed++;
            if (next != null) {
                chain.tokens.add(next);
            }
        }
        List<Video> page = videos.size() > pageSize ? new ArrayList<>(videos.subList(0, pageSize)) : videos;
        return new SearchPage(page, next != null);
    }

    private ObjectNode context() {
        ObjectNode ctx = mapper.createObjectNode();
        ObjectNode client = ctx.putObject("client");
        client.put("clientName", "WEB");
        client.put("clientVersion", CLIENT_VERSION);
        client.put("hl", "pt");
        client.put("gl", "BR");
        return ctx;
    }

    private JsonNode post(ObjectNode body) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(SEARCH_URL))
                .timeout(TIMEOUT)
                .header("Content-Type", "application/json")
                .header("User-Agent", USER_AGENT)
                .header("Accept-Language", "pt-BR,pt;q=0.9,en;q=0.8")
                .header("Origin", "https://www.youtube.com")
                .header("Referer", "https://www.youtube.com/")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> response = Net.send(http, request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() != 200) {
            throw new IOException("HTTP " + response.statusCode() + " na busca do YouTube");
        }
        return mapper.readTree(response.body());
    }

    /** Percorre um item de seção procurando videoRenderer; ignora canais, playlists e Shorts. */
    private void collectVideos(JsonNode node, List<Video> out) {
        if (node == null || node.isMissingNode()) {
            return;
        }
        JsonNode video = node.path("videoRenderer");
        if (video.isObject()) {
            Video parsed = toVideo(video);
            if (parsed != null) {
                out.add(parsed);
            }
            return;
        }
        JsonNode section = node.path("itemSectionRenderer").path("contents");
        if (section.isArray()) {
            for (JsonNode child : section) {
                JsonNode v = child.path("videoRenderer");
                if (v.isObject()) {
                    Video parsed = toVideo(v);
                    if (parsed != null) {
                        out.add(parsed);
                    }
                }
            }
        }
    }

    private String continuationToken(JsonNode node) {
        JsonNode token = node.path("continuationItemRenderer").path("continuationEndpoint")
                .path("continuationCommand").path("token");
        if (token.isTextual() && !token.asText().isBlank()) {
            return token.asText();
        }
        return null;
    }

    private Video toVideo(JsonNode v) {
        String id = v.path("videoId").asText("");
        if (!VIDEO_ID.matcher(id).matches()) {
            return null;
        }
        String title = text(v.path("title"));
        if (title.isBlank()) {
            return null;
        }
        // Descarta estreias/próximos e transmissões ao vivo (não abrem no player offline).
        boolean live = false;
        for (JsonNode overlay : v.path("thumbnailOverlays")) {
            String style = overlay.path("thumbnailOverlayTimeStatusRenderer").path("style").asText("");
            if ("LIVE".equalsIgnoreCase(style)) {
                live = true;
            }
            if ("UPCOMING".equalsIgnoreCase(style)) {
                return null;
            }
        }
        for (JsonNode badge : v.path("badges")) {
            String label = badge.path("metadataBadgeRenderer").path("label").asText("")
                    + " " + badge.path("metadataBadgeRenderer").path("style").asText("");
            String upper = label.toUpperCase(Locale.ROOT);
            if (upper.contains("LIVE_NOW") || upper.contains("AO VIVO")) {
                live = true;
            }
            if (upper.contains("UPCOMING") || upper.contains("EM BREVE") || upper.contains("PREMIERE")
                    || upper.contains("ESTREIA")) {
                return null;
            }
        }
        String channel = "";
        JsonNode owner = v.path("ownerText").path("runs");
        if (owner.isArray() && owner.size() > 0) {
            channel = owner.get(0).path("text").asText("");
        }
        long duration = parseDuration(v.path("lengthText").path("simpleText").asText(""));
        Long views = parseViews(v.path("viewCountText").path("simpleText").asText(""));
        if (live) {
            duration = -1;
        }
        String thumbnail = "https://i.ytimg.com/vi/" + id + "/mqdefault.jpg";
        String watchUrl = "https://www.youtube.com/watch?v=" + id;
        return new Video(id, title, channel, duration, views, thumbnail, watchUrl, live);
    }

    private static String text(JsonNode node) {
        if (node == null) {
            return "";
        }
        if (node.has("simpleText")) {
            return node.path("simpleText").asText("").trim();
        }
        StringBuilder sb = new StringBuilder();
        for (JsonNode run : node.path("runs")) {
            sb.append(run.path("text").asText(""));
        }
        return sb.toString().trim();
    }

    /** "5:48" ou "1:02:03" -> segundos. */
    static long parseDuration(String raw) {
        if (raw == null || raw.isBlank()) {
            return -1;
        }
        String[] parts = raw.trim().split(":");
        long total = 0;
        for (String part : parts) {
            try {
                total = total * 60 + Long.parseLong(part.trim());
            } catch (NumberFormatException e) {
                return -1;
            }
        }
        return total;
    }

    /** "9.716.848 visualizações", "83,9 mil visualizações", "1.2M views" -> número aproximado. */
    static Long parseViews(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String lower = raw.toLowerCase(Locale.ROOT);
        Matcher m = NUMBER.matcher(lower);
        if (!m.find()) {
            return null;
        }
        String number = m.group(1);
        String rest = lower.substring(m.end()).trim();
        double multiplier = 1;
        if (rest.startsWith("mil") || rest.startsWith("k")) {
            multiplier = 1_000;
        } else if (rest.startsWith("mi") || rest.startsWith("m") || rest.startsWith("million")) {
            multiplier = 1_000_000;
        } else if (rest.startsWith("bi") || rest.startsWith("b")) {
            multiplier = 1_000_000_000;
        }
        try {
            double value;
            if (multiplier > 1) {
                if (number.contains(",") && number.contains(".")) {
                    number = number.replace(".", "").replace(",", ".");
                } else if (number.contains(",")) {
                    number = number.replace(",", ".");
                }
                value = Double.parseDouble(number);
            } else {
                value = Double.parseDouble(number.replace(".", "").replace(",", ""));
            }
            long result = Math.round(value * multiplier);
            return result > 0 ? result : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
