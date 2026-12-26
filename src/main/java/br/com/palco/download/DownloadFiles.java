package br.com.palco.download;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Arquivos auxiliares que o yt-dlp cria ao baixar vídeo e áudio separados
 * (ex.: {@code Titulo [id].f140.m4a}, {@code Titulo [id].f137.mp4}, {@code .part}).
 *
 * <p>Depois que o vídeo final é montado — ou quando o vídeo baixado é removido —
 * essas sobras não servem para nada e são apagadas junto com o vídeo.</p>
 */
public final class DownloadFiles {
    /** Parte intermediária de formato: {@code .f140.m4a}, {@code .f137.mp4.part}... */
    private static final Pattern FORMAT_PART = Pattern.compile("^\\.f\\d+\\.[A-Za-z0-9]+(\\.part)?$");
    /** Arquivo só de áudio com o id do vídeo: {@code .m4a}, {@code .opus}, {@code .webm.part}... */
    private static final Pattern AUDIO_ONLY = Pattern.compile("^\\.(m4a|opus|aac|ogg|mp3|flac|wav)(\\.part)?$");

    private DownloadFiles() {
    }

    /**
     * Apaga, na pasta do arquivo mantido, as sobras do download do mesmo vídeo
     * (áudio separado em {@code .m4a}, partes {@code .fNNN.*}, {@code .part}, {@code .ytdl}).
     *
     * @param keep    arquivo final que deve ser preservado (pode não existir)
     * @param videoId id do vídeo do YouTube
     * @return os arquivos apagados
     */
    public static List<Path> deleteLeftovers(Path keep, String videoId) {
        List<Path> deleted = new ArrayList<>();
        if (keep == null || videoId == null || videoId.isBlank()) {
            return deleted;
        }
        Path dir = keep.toAbsolutePath().getParent();
        if (dir == null || !Files.isDirectory(dir)) {
            return deleted;
        }
        String marker = "[" + videoId + "].";
        Path normalizedKeep = keep.toAbsolutePath().normalize();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
            for (Path entry : stream) {
                if (!Files.isRegularFile(entry)) {
                    continue;
                }
                Path normalized = entry.toAbsolutePath().normalize();
                if (normalized.equals(normalizedKeep)) {
                    continue;
                }
                String name = entry.getFileName().toString();
                int idx = name.indexOf(marker);
                if (idx < 0) {
                    continue;
                }
                String tail = name.substring(idx + videoId.length() + 2); // depois de "[id]"
                if (isLeftover(tail)) {
                    try {
                        Files.deleteIfExists(entry);
                        deleted.add(entry);
                    } catch (IOException ignored) {
                    }
                }
            }
        } catch (IOException ignored) {
        }
        return deleted;
    }

    /** {@code tail} é o trecho do nome depois de {@code [id]} (ex.: {@code .f140.m4a}, {@code .m4a}). */
    static boolean isLeftover(String tail) {
        if (tail == null || tail.isEmpty()) {
            return false;
        }
        String t = tail.trim();
        String lower = t.toLowerCase(Locale.ROOT);
        if (FORMAT_PART.matcher(t).matches() || AUDIO_ONLY.matcher(lower).matches()) {
            return true;
        }
        return lower.endsWith(".part") || lower.endsWith(".ytdl");
    }
}
