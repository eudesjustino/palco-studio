package br.com.palco.search;

import br.com.palco.core.ProcessResult;
import br.com.palco.domain.Video;
import br.com.palco.ytdlp.YtDlp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Busca no YouTube usando yt-dlp em modo "flat playlist": uma única requisição
 * traz os resultados com título, canal, duração e visualizações, sem abrir cada
 * vídeo. A paginação usa --playlist-start/--playlist-end sobre o ytsearch.
 *
 * O ytsearch também devolve canais e playlists; eles são descartados para que
 * a lista contenha somente vídeos, como na pesquisa do próprio YouTube.
 */
public final class YtDlpSearchProvider implements SearchProvider {
    private static final Duration TIMEOUT = Duration.ofSeconds(45);
    private static final Pattern VIDEO_ID = Pattern.compile("[A-Za-z0-9_-]{11}");
    private final YtDlp ytDlp;
    private final ObjectMapper mapper;

    public YtDlpSearchProvider(YtDlp ytDlp, ObjectMapper mapper) {
        this.ytDlp = ytDlp;
        this.mapper = mapper;
    }

    @Override
    public String name() {
        return "yt-dlp";
    }

    @Override
    public List<Video> search(String query, int startIndex, int limit) {
        return searchPage(query, startIndex, limit).videos();
    }

    @Override
    public SearchPage searchPage(String query, int startIndex, int limit) {
        int pageSize = Math.max(1, limit);
        int position = Math.max(1, startIndex);
        List<Video> videos = new ArrayList<>();
        boolean hasMore = false;

        // Se a página bruta trouxer canais/playlists, completa a página com os
        // resultados seguintes para não encurtar a lista nem a paginação.
        for (int attempt = 0; attempt < 4 && videos.size() < pageSize; attempt++) {
            int missing = pageSize - videos.size();
            RawPage raw = fetchRaw(query, position, missing);
            for (Video video : raw.videos()) {
                if (videos.size() >= pageSize) {
                    break;
                }
                videos.add(video);
            }
            hasMore = raw.rawCount() >= raw.requested();
            position += raw.rawCount();
            if (!hasMore || raw.rawCount() == 0) {
                break;
            }
        }

        if (videos.isEmpty() && startIndex <= 1) {
            throw new SearchException("Nenhum vídeo foi encontrado para “" + query + "”.");
        }
        return new SearchPage(videos, hasMore);
    }

    private ProcessResult runSearch(List<String> baseArgs, List<String> auth, String ytQuery) {
        List<String> args = new ArrayList<>(baseArgs);
        args.addAll(auth);
        args.add(ytQuery);
        return ytDlp.run(args, TIMEOUT);
    }

    private RawPage fetchRaw(String query, int start, int count) {
        int end = start + count - 1;
        List<String> args = new ArrayList<>();
        args.add("--flat-playlist");
        args.add("--dump-single-json");
        args.add("--no-warnings");
        args.add("--skip-download");
        args.add("--socket-timeout");
        args.add("10");
        args.add("--playlist-start");
        args.add(String.valueOf(start));
        args.add("--playlist-end");
        args.add(String.valueOf(end));

        String ytQuery = "ytsearch" + end + ":" + query;
        List<String> auth = new ArrayList<>(ytDlp.authOptions());
        ProcessResult result = runSearch(args, auth, ytQuery);
        if (result.timedOut()) {
            throw new SearchException("A consulta ao YouTube demorou demais para responder. Tente novamente.");
        }
        if (!result.ok()) {
            String raw = result.stderr().isBlank() ? result.stdout() : result.stderr();
            List<String> auto = auth.isEmpty() ? ytDlp.autoCookieOptions() : List.of();
            if (YtDlp.isBotCheck(raw) && !auto.isEmpty()) {
                result = runSearch(args, auto, ytQuery);
                if (result.timedOut()) {
                    throw new SearchException("A consulta ao YouTube demorou demais para responder. Tente novamente.");
                }
                if (!result.ok()) {
                    throw new SearchException(YtDlp.friendlyError(result.stderr().isBlank() ? result.stdout() : result.stderr()));
                }
            } else {
                throw new SearchException(YtDlp.friendlyError(raw));
            }
        }
        try {
            JsonNode root = mapper.readTree(result.stdout());
            JsonNode entries = root.path("entries");
            int rawCount = entries.isArray() ? entries.size() : 0;
            List<Video> videos = new ArrayList<>();
            if (entries.isArray()) {
                for (JsonNode entry : entries) {
                    Video video = toVideo(entry);
                    if (video != null) {
                        videos.add(video);
                    }
                }
            }
            return new RawPage(videos, rawCount, count);
        } catch (IOException e) {
            throw new SearchException("Resposta inesperada do yt-dlp. Verifique se a instalação está atualizada.", e);
        }
    }

    private Video toVideo(JsonNode entry) {
        String ieKey = entry.path("ie_key").asText("");
        if (!ieKey.isBlank() && !"Youtube".equalsIgnoreCase(ieKey)) {
            return null;
        }
        String id = entry.path("id").asText("");
        if (!VIDEO_ID.matcher(id).matches()) {
            return null;
        }
        String url = entry.path("url").asText("");
        if (url.contains("/channel/") || url.contains("/playlist") || url.contains("/user/")) {
            return null;
        }
        String title = entry.path("title").asText("");
        if (title.isBlank()) {
            return null;
        }
        String liveStatus = entry.path("live_status").asText("");
        if ("is_upcoming".equalsIgnoreCase(liveStatus)) {
            return null;
        }
        String channel = firstNonBlank(
                entry.path("channel").asText(""),
                entry.path("uploader").asText(""),
                entry.path("creator").asText("")
        );
        long duration = entry.path("duration").isNumber() ? entry.path("duration").asLong(-1) : -1;
        Long views = entry.path("view_count").isNumber() ? entry.path("view_count").asLong() : null;
        boolean live = "is_live".equalsIgnoreCase(liveStatus);
        // mqdefault é sempre 16:9 (320x180) e existe para todos os vídeos.
        String thumbnail = "https://i.ytimg.com/vi/" + id + "/mqdefault.jpg";
        String watchUrl = "https://www.youtube.com/watch?v=" + id;
        return new Video(id, title, channel, duration, views, thumbnail, watchUrl, live);
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return "";
    }

    private record RawPage(List<Video> videos, int rawCount, int requested) {
    }
}
