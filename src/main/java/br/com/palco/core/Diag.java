package br.com.palco.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * Log de diagnóstico em {@code <dados do app>/logs/palco.log}.
 *
 * <p>Registra o que aconteceu em cada tentativa de reprodução (qual perfil foi
 * usado, se o VLC aceitou, se precisou baixar etc.), para que um problema
 * relatado pelo operador possa ser investigado depois. É leve (uma linha por
 * evento), nunca lança exceção e gira o arquivo em ~1,5 MB.</p>
 */
public final class Diag {
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");
    private static final long MAX_BYTES = 1_500_000L;
    private static final Object LOCK = new Object();
    private static volatile Path logFile;

    private Diag() {
    }

    /** Define a pasta de logs (chamado uma vez na inicialização do app). */
    public static void init(Path logsDir) {
        if (logsDir == null) {
            return;
        }
        try {
            Files.createDirectories(logsDir);
            logFile = logsDir.resolve("palco.log");
        } catch (IOException | RuntimeException e) {
            logFile = null;
        }
    }

    public static Path file() {
        return logFile;
    }

    public static void log(String tag, String message) {
        System.out.println("[Palco][" + tag + "] " + message);
        Path f = logFile;
        if (f == null) {
            return;
        }
        synchronized (LOCK) {
            try {
                if (Files.isRegularFile(f) && Files.size(f) > MAX_BYTES) {
                    Path old = f.resolveSibling("palco.log.1");
                    Files.move(f, old, StandardCopyOption.REPLACE_EXISTING);
                }
                String line = LocalDateTime.now().format(TS) + " [" + tag + "] " + message + System.lineSeparator();
                Files.writeString(f, line, StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (IOException | RuntimeException ignored) {
                // diagnóstico nunca pode atrapalhar a reprodução
            }
        }
    }

    /** URL curta para o log: só host + caminho, sem parâmetros (assinaturas). */
    public static String shortUrl(String url) {
        if (url == null) {
            return "";
        }
        int query = url.indexOf('?');
        String base = query < 0 ? url : url.substring(0, query);
        int scheme = base.indexOf("://");
        if (scheme >= 0) {
            base = base.substring(scheme + 3);
        }
        if (base.length() > 80) {
            base = base.substring(0, 80) + "…";
        }
        return base;
    }
}
