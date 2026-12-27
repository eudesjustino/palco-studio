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
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/**
 * Pré-carga dos itens da Fila: os primeiros megabytes de cada vídeo (se
 * online) são baixados em segundo plano para {@code <tmp>/prefetch}. Quando o
 * item começa (prévia ou show), o relay adota esses bytes como o começo do
 * próprio cache e continua o download do ponto onde a pré-carga parou — o
 * vídeo abre quase na hora, como se já estivesse no buffer.
 *
 * <p>Os arquivos são apagados ao abrir/fechar o app e quando ficam velhos
 * (TTL), para não ocupar disco com pré-cargas que nunca foram usadas.</p>
 */
public final class PrefetchCache implements AutoCloseable {
    /** Quantos bytes de cada faixa são baixados por item (vídeo e áudio DASH). */
    public static final long DEFAULT_BYTES = 6L * 1024 * 1024;
    /** Pré-carga que não foi usada em nenhum item até este tempo é descartada. */
    private static final long TTL_MS = 45 * 60 * 1000L;
    /** Teto de faixas guardadas (cada item DASH ocupa duas): as mais velhas saem primeiro. */
    private static final int MAX_ENTRIES = 40;

    private static final class Entry {
        final String key;
        final Path part;
        final Path done;
        final long total;
        final Map<String, String> headers;
        final long startedAt = System.currentTimeMillis();
        volatile boolean cancelled;
        volatile InputStream in;
        volatile Thread thread;

        Entry(String key, Path part, Path done, long total, Map<String, String> headers) {
            this.key = key;
            this.part = part;
            this.done = done;
            this.total = total;
            this.headers = headers == null ? Map.of() : headers;
        }
    }

    private final Path dir;
    private final Map<String, Entry> entries = new ConcurrentHashMap<>();
    private volatile boolean closed;
    /** Diz se a pré-carga de um vídeo deve ficar guardada (ex.: ainda está na Fila). */
    private final Predicate<String> keep;

    public PrefetchCache(Path tmpDir) throws IOException {
        this(tmpDir, id -> true);
    }

    public PrefetchCache(Path tmpDir, Predicate<String> keep) throws IOException {
        this.dir = tmpDir.resolve("prefetch");
        this.keep = keep == null ? id -> true : keep;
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
        startTrack(key + "|v", stream.mediaUrl(), n, stream.totalBytes(), MediaRelay.headersFor(stream, false));
        if (stream.hasAudio()) {
            startTrack(key + "|a", stream.audioUrl(), n, stream.totalBytes(), MediaRelay.headersFor(stream, true));
        }
    }

    private void startTrack(String trackKey, String url, long bytes, long total, Map<String, String> headers) {
        Entry e = new Entry(trackKey, fileFor(trackKey, ".part"), fileFor(trackKey, ".bin"), total, headers);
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

    /**
     * Como {@link #start(String, ResolvedStream, long)}, mas espera as faixas
     * terminarem de baixar (ou o tempo limite). A fila usa isso para
     * pré-carregar um item de cada vez, sem várias conexões disputando a banda
     * com o vídeo que está tocando.
     *
     * @return {@code true} se todas as faixas terminaram dentro do tempo
     */
    public boolean startAndWait(String key, ResolvedStream stream, long bytes, long timeoutMs) {
        if (closed || key == null || stream == null || stream.local() || stream.mediaUrl() == null) {
            return false;
        }
        start(key, stream, bytes);
        long deadline = System.currentTimeMillis() + Math.max(0, timeoutMs);
        List<String> tracks = new ArrayList<>();
        tracks.add(key + "|v");
        if (stream.hasAudio()) {
            tracks.add(key + "|a");
        }
        boolean allDone = true;
        for (String track : tracks) {
            Entry e = entries.get(track);
            if (e == null) {
                continue; // já existia pronta (ou foi descartada)
            }
            Thread t = e.thread;
            long spin = System.currentTimeMillis() + 200;
            while (t == null && System.currentTimeMillis() < spin) {
                Thread.onSpinWait();
                t = e.thread;
            }
            while (t != null && t.isAlive()) {
                if (entries.get(track) != e) {
                    break; // o relay já tomou a pré-carga para tocar
                }
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) {
                    allDone = false;
                    break;
                }
                try {
                    t.join(Math.min(left, 250));
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    return false;
                }
                t = e.thread;
            }
        }
        return allDone;
    }

    /** Há pré-carga (pronta ou em andamento) para a chave? */
    public boolean has(String key) {
        return key != null && entries.containsKey(key + "|v");
    }

    /** Cancela e apaga a pré-carga de um vídeo que saiu da Fila. */
    public void removeVideo(String videoId) {
        if (videoId == null || videoId.isBlank()) {
            return;
        }
        for (String key : new ArrayList<>(entries.keySet())) {
            if (BufferStore.videoIdOf(key).equals(videoId)) {
                Entry e = entries.remove(key);
                if (e != null) {
                    e.cancelled = true;
                    InputStream in = e.in;
                    if (in != null) {
                        try {
                            in.close();
                        } catch (IOException ignored) {
                        }
                    }
                    deleteQuietly(e);
                }
            }
        }
    }

    private void download(Entry e, String url, long bytes) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) URI.create(url).toURL().openConnection();
            conn.setConnectTimeout(8_000);
            conn.setReadTimeout(10_000);
            // Os mesmos cabeçalhos do link (User-Agent do cliente do yt-dlp etc.), como no relay.
            for (Map.Entry<String, String> h : e.headers.entrySet()) {
                if (h.getKey() == null || h.getValue() == null) {
                    continue;
                }
                String name = h.getKey().trim();
                if (name.isEmpty() || "host".equalsIgnoreCase(name) || "connection".equalsIgnoreCase(name)
                        || "content-length".equalsIgnoreCase(name) || "range".equalsIgnoreCase(name)
                        || "accept-encoding".equalsIgnoreCase(name)) {
                    continue;
                }
                conn.setRequestProperty(name, h.getValue());
            }
            if (conn.getRequestProperty("User-Agent") == null) {
                conn.setRequestProperty("User-Agent", MediaRelay.BROWSER_USER_AGENT);
            }
            if (conn.getRequestProperty("Referer") == null) {
                conn.setRequestProperty("Referer", MediaRelay.YOUTUBE_REFERRER);
            }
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
        List<Entry> finished = new ArrayList<>();
        for (Map.Entry<String, Entry> me : entries.entrySet()) {
            Entry e = me.getValue();
            Thread t = e.thread;
            boolean done = t != null && !t.isAlive();
            // Item que continua na Fila não expira: é o buffer que faz o vídeo
            // abrir na hora quando o operador tocar de novo.
            boolean stillWanted = keep.test(BufferStore.videoIdOf(e.key));
            if (now - e.startedAt > TTL_MS && done && !stillWanted) {
                if (entries.remove(me.getKey(), e)) {
                    deleteQuietly(e);
                }
            } else if (done) {
                finished.add(e);
            }
        }
        if (entries.size() > MAX_ENTRIES) {
            finished.sort(Comparator.comparingLong(x -> x.startedAt));
            for (Entry e : finished) {
                if (entries.size() <= MAX_ENTRIES) {
                    break;
                }
                if (keep.test(BufferStore.videoIdOf(e.key)) && entries.size() <= MAX_ENTRIES * 2) {
                    continue; // os itens da Fila saem por último
                }
                if (entries.remove(e.key, e)) {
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
