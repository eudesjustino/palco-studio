package br.com.palco.media.relay;

import br.com.palco.core.Diag;
import br.com.palco.media.ResolvedStream;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Pré-carga do próximo item da Fila: enquanto um vídeo toca, os primeiros
 * megabytes do próximo (se online) são baixados em segundo plano para
 * {@code <tmp>/prefetch}. Quando o item começa, o relay adota esses bytes como
 * o começo do próprio cache e continua o download do ponto onde a pré-carga
 * parou — o vídeo abre quase na hora, como se já estivesse no buffer.
 *
 * <p>Os arquivos são apagados ao abrir/fechar o app e quando ficam velhos
 * (TTL), para não ocupar disco com pré-cargas que nunca foram usadas.</p>
 */
public final class PrefetchCache implements AutoCloseable {
    /** Quantos bytes de cada faixa são baixados por item (vídeo e áudio DASH). */
    public static final long DEFAULT_BYTES = 6L * 1024 * 1024;
    /** Pré-carga que não foi usada em nenhum item até este tempo é descartada. */
    private static final long TTL_MS = 10 * 60 * 1000L;

    private static final class Entry {
        final String key;
        final Path part;
        final Path done;
        final long total;
        final long startedAt = System.currentTimeMillis();
        volatile boolean cancelled;
        volatile InputStream in;
        volatile Thread thread;

        Entry(String key, Path part, Path done, long total) {
            this.key = key;
            this.part = part;
            this.done = done;
            this.total = total;
        }
    }

    private final Path dir;
    private final Map<String, Entry> entries = new ConcurrentHashMap<>();
    private volatile boolean closed;

    public PrefetchCache(Path tmpDir) throws IOException {
        this.dir = tmpDir.resolve("prefetch");
        Files.createDirectories(dir);
        clean(dir);
    }

    /**
     * Começa a pré-carga (em segundo plano) dos primeiros {@code bytes} de cada
     * faixa do stream, identificados por {@code key} (a chave de cache do
     * {@link ResolvedStream}).
     */
    public void start(String key, ResolvedStream stream, long bytes) {
        if (closed || key == null || stream == null || stream.local() || stream.mediaUrl() == null) {
            return;
        }
        long n = Math.max(0, bytes);
        if (n <= 0) {
            return;
        }
        cleanupExpired();
        startTrack(key + "|v", stream.mediaUrl(), n, stream.totalBytes());
        if (stream.hasAudio()) {
            startTrack(key + "|a", stream.audioUrl(), n, stream.totalBytes());
        }
    }

    private void startTrack(String trackKey, String url, long bytes, long total) {
        Entry e = new Entry(trackKey, fileFor(trackKey, ".part"), fileFor(trackKey, ".bin"), total);
        if (entries.putIfAbsent(trackKey, e) != null) {
            return; // já existe pré-carga (em andamento ou pronta) para esta faixa
        }
        try {
            Files.deleteIfExists(e.part);
            Files.deleteIfExists(e.done);
        } catch (IOException ignored) {
        }
        Thread t = Thread.ofVirtual().name("palco-prefetch-" + trackKey).start(() -> download(e, url, bytes));
        e.thread = t;
    }

    private void download(Entry e, String url, long bytes) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) URI.create(url).toURL().openConnection();
            conn.setConnectTimeout(8_000);
            conn.setReadTimeout(10_000);
            conn.setRequestProperty("User-Agent", MediaRelay.BROWSER_USER_AGENT);
            conn.setRequestProperty("Referer", MediaRelay.YOUTUBE_REFERRER);
            conn.setRequestProperty("Range", "bytes=0-" + (bytes - 1));
            conn.setRequestProperty("Accept-Encoding", "identity");
            int code = conn.getResponseCode();
            if (code != 200 && code != 206) {
                Diag.log("relay", "pré-carga " + e.key + ": servidor respondeu HTTP " + code + " — desistindo");
                return;
            }
            long written = 0;
            try (InputStream in = conn.getInputStream(); OutputStream out = Files.newOutputStream(e.part)) {
                e.in = in;
                byte[] buf = new byte[64 * 1024];
                while (written < bytes && !e.cancelled && !closed) {
                    int n = in.read(buf, 0, (int) Math.min(buf.length, bytes - written));
                    if (n < 0) {
                        break;
                    }
                    out.write(buf, 0, n);
                    written += n;
                }
                out.flush();
            }
            if (e.cancelled || closed) {
                return;
            }
            Files.move(e.part, e.done, StandardCopyOption.REPLACE_EXISTING);
            Diag.log("relay", "pré-carga " + e.key + ": " + (written / 1024) + " KB prontos");
        } catch (Exception ex) {
            if (!e.cancelled && !closed) {
                Diag.log("relay", "pré-carga " + e.key + ": interrompida (" + ex.getMessage() + ")");
            }
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
            e.in = null;
            if (e.cancelled || closed) {
                try {
                    Files.deleteIfExists(e.part);
                } catch (IOException ignored) {
                }
            }
        }
    }

    /**
     * Retira a pré-carga de uma faixa ({@code trackKey} = chave + "|v" ou "|a")
     * para o relay usar. Cancela o download em andamento e devolve o arquivo
     * com os bytes já baixados (um prefixo válido do arquivo), ou {@code null}
     * se não houver nada aproveitável.
     */
    public Path take(String trackKey, long expectedTotal) {
        Entry e = entries.remove(trackKey);
        if (e == null) {
            return null;
        }
        e.cancelled = true;
        InputStream in = e.in;
        if (in != null) {
            try {
                in.close();
            } catch (IOException ignored) {
            }
        }
        Thread t = e.thread;
        if (t != null) {
            try {
                t.join(2_000);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }
        if (expectedTotal > 0 && e.total > 0 && expectedTotal != e.total) {
            Diag.log("relay", "pré-carga " + e.key + " descartada: o tamanho do vídeo mudou ("
                    + e.total + " → " + expectedTotal + ")");
            deleteQuietly(e);
            return null;
        }
        Path p = Files.isRegularFile(e.done) ? e.done : Files.isRegularFile(e.part) ? e.part : null;
        if (p == null) {
            return null;
        }
        try {
            if (Files.size(p) <= 0) {
                Files.deleteIfExists(p);
                return null;
            }
            if (p.equals(e.part)) {
                Files.move(e.part, e.done, StandardCopyOption.REPLACE_EXISTING);
                p = e.done;
            }
            return p;
        } catch (IOException ex) {
            return null;
        }
    }

    /** Descarta pré-cargas velhas que nunca foram usadas. */
    private void cleanupExpired() {
        long now = System.currentTimeMillis();
        for (Map.Entry<String, Entry> me : entries.entrySet()) {
            Entry e = me.getValue();
            Thread t = e.thread;
            if (now - e.startedAt > TTL_MS && (t == null || !t.isAlive())) {
                if (entries.remove(me.getKey(), e)) {
                    deleteQuietly(e);
                }
            }
        }
    }

    private void cancelAll() {
        for (Map.Entry<String, Entry> me : entries.entrySet()) {
            Entry e = me.getValue();
            e.cancelled = true;
            InputStream in = e.in;
            if (in != null) {
                try {
                    in.close();
                } catch (IOException ignored) {
                }
            }
            Thread t = e.thread;
            if (t != null) {
                try {
                    t.join(500);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
            }
            deleteQuietly(e);
        }
        entries.clear();
    }

    private static void deleteQuietly(Entry e) {
        try {
            Files.deleteIfExists(e.part);
        } catch (IOException ignored) {
        }
        try {
            Files.deleteIfExists(e.done);
        } catch (IOException ignored) {
        }
    }

    private Path fileFor(String trackKey, String ext) {
        String safe = trackKey.replaceAll("[^A-Za-z0-9._-]", "_");
        if (safe.length() > 80) {
            safe = safe.substring(0, 80);
        }
        return dir.resolve(safe + ext);
    }

    private static void clean(Path dir) {
        try (var list = Files.list(dir)) {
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
        closed = true;
        cancelAll();
        clean(dir);
    }
}
