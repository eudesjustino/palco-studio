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
 *
 * <p><b>Log estruturado (Fase E)</b>: além do texto, {@link #event(String, String, Object...)}
 * grava cada acontecimento como uma linha JSON em {@code logs/eventos.jsonl}
 * ({@code ts}, {@code area}, {@code evento} e os campos do evento, na ordem
 * dada) — é o que o diagnóstico exportado leva e o que permite filtrar por
 * sessão, tela, vídeo ou estado sem interpretar texto livre. A mesma chamada
 * escreve uma linha legível em {@code palco.log}.</p>
 */
public final class Diag {
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");
    private static final DateTimeFormatter TS_ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS");
    private static final long MAX_BYTES = 1_500_000L;
    private static final Object LOCK = new Object();
    private static volatile Path logFile;
    private static volatile Path eventsFile;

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
            eventsFile = logsDir.resolve("eventos.jsonl");
        } catch (IOException | RuntimeException e) {
            logFile = null;
            eventsFile = null;
        }
    }

    public static Path file() {
        return logFile;
    }

    /** Volta ao estado sem arquivo (o app chama {@link #init} uma vez; os testes restauram assim). */
    static void reset() {
        logFile = null;
        eventsFile = null;
    }

    /** Arquivo do log estruturado ({@code eventos.jsonl}), ou null antes do {@link #init}. */
    public static Path eventsFile() {
        return eventsFile;
    }

    public static void log(String tag, String message) {
        System.out.println("[Palco][" + tag + "] " + message);
        Path f = logFile;
        if (f == null) {
            return;
        }
        String line = LocalDateTime.now().format(TS) + " [" + tag + "] " + message + System.lineSeparator();
        synchronized (LOCK) {
            append(f, "palco.log.1", line);
        }
    }

    /**
     * Acontecimento estruturado: grava uma linha JSON em {@code eventos.jsonl}
     * e a mesma informação legível em {@code palco.log}.
     *
     * @param area      área do app ("sessao", "play", "relay"…)
     * @param name      nome do evento ("aberta", "mudou", "exportado"…)
     * @param keyValues pares chave/valor na ordem em que devem sair no JSON
     */
    public static void event(String area, String name, Object... keyValues) {
        String readable = name + (keyValues != null && keyValues.length >= 2 ? " " + readable(keyValues) : "");
        log(area == null ? "evento" : area, readable);
        Path f = eventsFile;
        if (f == null) {
            return;
        }
        String json = jsonLine(area, name, keyValues) + "\n";
        synchronized (LOCK) {
            append(f, "eventos.jsonl.1", json);
        }
    }

    /** Linha JSON do evento (sem o {@code \n} final). Pública para o diagnóstico e os testes. */
    public static String jsonLine(String area, String name, Object... keyValues) {
        StringBuilder sb = new StringBuilder(160);
        sb.append("{\"ts\":").append(quote(LocalDateTime.now().format(TS_ISO)))
                .append(",\"area\":").append(quote(area == null ? "" : area))
                .append(",\"evento\":").append(quote(name == null ? "" : name));
        if (keyValues != null) {
            for (int i = 0; i + 1 < keyValues.length; i += 2) {
                Object key = keyValues[i];
                if (key == null) {
                    continue;
                }
                sb.append(',').append(quote(String.valueOf(key))).append(':').append(jsonValue(keyValues[i + 1]));
            }
        }
        return sb.append('}').toString();
    }

    /** Pares "chave=valor" em texto, para a linha legível. */
    static String readable(Object... keyValues) {
        StringBuilder sb = new StringBuilder();
        if (keyValues != null) {
            for (int i = 0; i + 1 < keyValues.length; i += 2) {
                Object key = keyValues[i];
                if (key == null) {
                    continue;
                }
                if (sb.length() > 0) {
                    sb.append(' ');
                }
                Object value = keyValues[i + 1];
                String text = value == null ? "" : String.valueOf(value);
                if (text.isEmpty() || text.indexOf(' ') >= 0 || text.indexOf('=') >= 0) {
                    sb.append(key).append("=\"").append(text.replace("\"", "'")).append('"');
                } else {
                    sb.append(key).append('=').append(text);
                }
            }
        }
        return sb.toString();
    }

    private static String jsonValue(Object value) {
        if (value == null) {
            return "null";
        }
        if (value instanceof Boolean || value instanceof Integer || value instanceof Long
                || value instanceof Short || value instanceof Byte) {
            return String.valueOf(value);
        }
        if (value instanceof Number n) {
            double d = n.doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d)) {
                return "null";
            }
            return String.valueOf(value);
        }
        return quote(String.valueOf(value));
    }

    /** Aspas e escapes de JSON para uma string. */
    static String quote(String text) {
        if (text == null) {
            return "null";
        }
        StringBuilder sb = new StringBuilder(text.length() + 2);
        sb.append('"');
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.append('"').toString();
    }

    /** Grava (ou gira em ~1,5 MB) — chamado com {@link #LOCK}. */
    private static void append(Path f, String rotatedName, String text) {
        try {
            if (Files.isRegularFile(f) && Files.size(f) > MAX_BYTES) {
                Path old = f.resolveSibling(rotatedName);
                Files.move(f, old, StandardCopyOption.REPLACE_EXISTING);
            }
            Files.writeString(f, text, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException | RuntimeException ignored) {
            // diagnóstico nunca pode atrapalhar a reprodução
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
