package br.com.palco.ytdlp;

import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Extrai o identificador de um vídeo do YouTube a partir de um link colado
 * pelo operador (watch, youtu.be, shorts, live, embed) ou do próprio ID.
 */
public final class YouTubeLinks {
    private static final int FLAGS = Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE;
    private static final Pattern[] PATTERNS = {
            Pattern.compile("(?:youtube\\.com|youtube-nocookie\\.com)/watch\\?(?:[^#]*&)?v=([A-Za-z0-9_-]{11})", FLAGS),
            Pattern.compile("youtu\\.be/([A-Za-z0-9_-]{11})", FLAGS),
            Pattern.compile("youtube\\.com/(?:shorts|live|embed|v)/([A-Za-z0-9_-]{11})", FLAGS)
    };
    private static final Pattern BARE_ID = Pattern.compile("[A-Za-z0-9_-]{11}");

    private YouTubeLinks() {
    }

    public static Optional<String> extractVideoId(String input) {
        if (input == null) {
            return Optional.empty();
        }
        String text = input.trim();
        if (text.isEmpty()) {
            return Optional.empty();
        }
        for (Pattern pattern : PATTERNS) {
            Matcher matcher = pattern.matcher(text);
            if (matcher.find()) {
                return Optional.of(matcher.group(1));
            }
        }
        if (text.startsWith("http://") || text.startsWith("https://")) {
            return Optional.empty();
        }
        return BARE_ID.matcher(text).matches() ? Optional.of(text) : Optional.empty();
    }

    public static String watchUrl(String videoId) {
        return "https://www.youtube.com/watch?v=" + videoId;
    }

    public static String thumbnailUrl(String videoId) {
        return "https://i.ytimg.com/vi/" + videoId + "/mqdefault.jpg";
    }
}
