package br.com.palco.media.relay;

import br.com.palco.core.Diag;
import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

/**
 * Uma "faixa" de mídia entregue ao VLC pelo relay local: o Palco baixa o
 * arquivo do YouTube (ou do endereço que o yt-dlp indicou) e o VLC lê de
 * {@code http://127.0.0.1:<porta>/r/<sessão>/<faixa>}.
 *
 * <p>Por que existe: o VLC falando direto com o YouTube é a parte frágil da
 * reprodução online — TLS/DNS lentos, 403 por User-Agent, quedas no meio do
 * stream sem retomada, duas conexões (vídeo + áudio) disputando a rede. Aqui
 * quem fala com o YouTube é o próprio app, com:</p>
 * <ul>
 *   <li><b>início pelos primeiros bytes</b>: assim que o primeiro bloco chega
 *       ao cache, o VLC já pode tocar (o relay espera no máximo
 *       {@link #SERVE_WAIT_MS} por bytes que ainda não chegaram);</li>
 *   <li><b>retomada transparente</b>: se a conexão cair, reconecta com
 *       {@code Range} do ponto onde parou — o VLC não percebe a queda;</li>
 *   <li><b>seek rápido</b>: um pedido {@code Range} para fora do trecho já
 *       baixado reinicia o download naquele ponto (sem baixar o meio);</li>
 *   <li><b>leitura adiantada limitada</b> ({@link #LOOKAHEAD_BYTES}) para não
 *       encher o disco em vídeos longos.</li>
 * </ul>
 *
 * <p>O download usa {@link HttpClient}: fechar o corpo da resposta cancela a
 * conexão na hora (sem drenar o resto do arquivo), que é o que permite trocar
 * de ponto no meio de um download sem esperar.</p>
 */
final class RelayTrack implements AutoCloseable {
    private static final int CHUNK = 64 * 1024;
    /** Quanto o download pode se adiantar em relação ao ponto que o VLC está lendo. */
    static final long LOOKAHEAD_BYTES = 32L * 1024 * 1024;
    /** Valor em uso (os testes reduzem para exercitar o limite sem baixar 32 MB). */
    static volatile long lookaheadBytes = LOOKAHEAD_BYTES;
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(8);
    /** Tempo máximo para o servidor começar a responder (cabeçalhos). */
    private static final Duration RESPONSE_TIMEOUT = Duration.ofSeconds(15);
    /** Sem nenhum byte novo por este tempo, a conexão é considerada travada e refeita. */
    private static final long READ_TIMEOUT_MS = 8_000;
    /** Reconexões seguidas sem nenhum byte novo antes de desistir. */
    private static final int MAX_RESUMES = 6;
    /** Quanto uma resposta ao VLC espera por bytes que ainda não chegaram do upstream. */
    private static final long SERVE_WAIT_MS = 15_000;

    /** Cliente HTTP compartilhado por todas as faixas (conexões HTTP/1.1, redirecionamentos seguidos). */
    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(CONNECT_TIMEOUT)
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    private final String name;
    private final String url;
    private final String userAgent;
    private final String referer;
    private final Path file;
    private final Object lock = new Object();

    // Estado protegido por lock.
    /** Offset no arquivo do upstream correspondente ao byte 0 do cache. */
    private long base;
    /** Bytes válidos no cache: [0, watermark). */
    private long watermark;
    /** Tamanho total do arquivo no upstream (-1 enquanto desconhecido). */
    private long total = -1;
    private boolean eof;
    private String error;
    private boolean closed;
    /** Posição (absoluta, no arquivo do upstream) do último byte entregue ao VLC. */
    private long servedPos;
    /** Muda a cada reinício do download (seek); o worker descarta o que estava lendo. */
    private int generation;

    private final RandomAccessFile raf;
    /** Corpo da resposta que está sendo lido agora (fechá-lo cancela a conexão). */
    private volatile InputStream currentIn;
    private volatile long lastDataAt;
    private final Thread worker;
    private final Thread stallWatch;

    RelayTrack(String name, String url, String userAgent, String referer, Path file) throws IOException {
        this.name = name;
        this.url = url;
        this.userAgent = userAgent;
        this.referer = referer;
        this.file = file;
        Files.deleteIfExists(file);
        this.raf = new RandomAccessFile(file.toFile(), "rw");
        this.worker = Thread.ofVirtual().name("palco-relay-" + name).start(this::run);
        this.stallWatch = Thread.ofVirtual().name("palco-relay-wd-" + name).start(this::watchStall);
    }

    /**
     * Espera o vídeo ter pelo menos {@code minBytes} no cache (ou o arquivo
     * terminar/errar). Devolve {@code true} quando há bytes para o VLC começar.
     */
    boolean awaitReady(long minBytes, long timeoutMs) {
        long deadline = System.currentTimeMillis() + Math.max(0, timeoutMs);
        synchronized (lock) {
            while (!closed && error == null && !eof && watermark < minBytes) {
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) {
                    break;
                }
                try {
                    lock.wait(Math.min(left, 100));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            return !closed && error == null && (watermark >= minBytes || eof) && (watermark > 0 || eof);
        }
    }

    /** Offset absoluto (no arquivo do upstream) já baixado — cresce conforme o download avança. */
    long position() {
        synchronized (lock) {
            return base + watermark;
        }
    }

    long total() {
        synchronized (lock) {
            return total;
        }
    }

    String error() {
        synchronized (lock) {
            return error;
        }
    }

    /** Texto curto para os logs: "vídeo 640 KB/12,3 MB" etc. */
    String describe() {
        synchronized (lock) {
            long t = total;
            return name + " " + kb(base + watermark) + (t > 0 ? "/" + kb(t) : "") + (eof ? " (completo)" : "");
        }
    }

    private static String kb(long bytes) {
        if (bytes < 1024 * 1024) {
            return (bytes / 1024) + " KB";
        }
        return String.format(java.util.Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0));
    }

    // ---------------------------------------------------------------- download

    private void run() {
        int resumes = 0;
        while (true) {
            long start;
            int gen;
            synchronized (lock) {
                if (closed || eof || error != null) {
                    return;
                }
                start = base + watermark;
                gen = generation;
            }
            InputStream in = null;
            long attemptAt = System.nanoTime();
            try {
                HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                        .timeout(RESPONSE_TIMEOUT)
                        .header("User-Agent", userAgent)
                        .header("Accept", "*/*")
                        .header("Accept-Encoding", "identity")
                        .header("Range", "bytes=" + start + "-")
                        .GET();
                if (referer != null && !referer.isBlank()) {
                    builder.header("Referer", referer);
                }
                HttpResponse<InputStream> response = CLIENT.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
                in = response.body();
                lastDataAt = System.currentTimeMillis();
                currentIn = in;
                int code = response.statusCode();
                Diag.log("relay", name + ": servidor de vídeo respondeu HTTP " + code + " em "
                        + (System.nanoTime() - attemptAt) / 1_000_000 + " ms (a partir de " + start + ")");
                if (code != 206 && code != 200) {
                    closeQuietly(in);
                    in = null;
                    currentIn = null;
                    String msg = "HTTP " + code;
                    if (code == 403 || code == 404 || code == 410 || code == 416) {
                        fail("servidor de vídeo recusou o link (" + msg + ")");
                        return;
                    }
                    if (++resumes > MAX_RESUMES) {
                        fail("servidor de vídeo respondeu " + msg);
                        return;
                    }
                    sleepQuiet(250L * resumes);
                    continue;
                }
                long respStart;
                long respTotal;
                if (code == 206) {
                    long[] cr = parseContentRange(response.headers().firstValue("content-range").orElse(null));
                    if (cr == null) {
                        fail("resposta inválida do servidor de vídeo (Content-Range)");
                        return;
                    }
                    respStart = cr[0];
                    respTotal = cr[2];
                } else {
                    respStart = 0;
                    respTotal = response.headers().firstValueAsLong("content-length").orElse(-1);
                }
                synchronized (lock) {
                    if (closed) {
                        return;
                    }
                    if (generation != gen) {
                        continue; // reinício pedido enquanto conectava: o finally fecha esta conexão
                    }
                    if (respTotal > 0) {
                        total = respTotal;
                    }
                }
                long skip = start - respStart;
                if (skip > 0) {
                    skipFully(in, skip);
                }
                byte[] buf = new byte[CHUNK];
                boolean restarted = false;
                while (true) {
                    throttle();
                    int n = in.read(buf);
                    if (n < 0) {
                        boolean truncated = false;
                        synchronized (lock) {
                            if (generation == gen && !closed) {
                                if (total > 0 && base + watermark < total) {
                                    // O servidor fechou antes do tamanho prometido: é queda, não fim.
                                    truncated = true;
                                } else {
                                    eof = true;
                                    if (total < 0) {
                                        total = base + watermark;
                                    }
                                    lock.notifyAll();
                                }
                            }
                        }
                        if (truncated) {
                            throw new IOException("fim inesperado do stream");
                        }
                        // Fim do arquivo: o worker fica vivo esperando um seek para
                        // fora do trecho baixado (o cache é reiniciado) ou o fechamento.
                        synchronized (lock) {
                            while (!closed && generation == gen) {
                                lock.wait(500);
                            }
                            if (closed) {
                                return;
                            }
                        }
                        restarted = true;
                        break;
                    }
                    if (n == 0) {
                        continue;
                    }
                    lastDataAt = System.currentTimeMillis();
                    boolean first = false;
                    synchronized (lock) {
                        if (generation == gen && !closed && watermark == 0) {
                            first = true;
                        }
                    }
                    if (first) {
                        Diag.log("relay", name + ": primeiros bytes em " + (System.nanoTime() - attemptAt) / 1_000_000
                                + " ms (a partir de " + start + ")");
                    }
                    synchronized (lock) {
                        if (closed) {
                            return;
                        }
                        if (generation != gen) {
                            restarted = true;
                        } else {
                            raf.seek(watermark);
                            raf.write(buf, 0, n);
                            watermark += n;
                            lock.notifyAll();
                            resumes = 0;
                        }
                    }
                    if (restarted) {
                        break;
                    }
                }
                // Reinício pedido (seek): volta ao laço para reconectar no novo ponto.
            } catch (IOException e) {
                if (closed) {
                    return;
                }
                boolean restart;
                synchronized (lock) {
                    restart = generation != gen;
                }
                if (restart) {
                    continue;
                }
                if (++resumes > MAX_RESUMES) {
                    fail("conexão com o vídeo caiu: " + e.getMessage());
                    return;
                }
                sleepQuiet(200L * resumes);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (RuntimeException e) {
                if (++resumes > MAX_RESUMES) {
                    fail("falha ao baixar o vídeo: " + e);
                    return;
                }
                sleepQuiet(200L * resumes);
            } finally {
                currentIn = null;
                closeQuietly(in);
            }
        }
    }

    /**
     * Vigia de travamento: se a conexão atual ficar {@link #READ_TIMEOUT_MS}
     * sem entregar nenhum byte novo, fecha o corpo da resposta (o que cancela a
     * conexão); o worker trata como queda e reconecta do ponto onde parou.
     */
    private void watchStall() {
        while (true) {
            try {
                Thread.sleep(1_000);
            } catch (InterruptedException e) {
                return;
            }
            synchronized (lock) {
                if (closed) {
                    return;
                }
            }
            InputStream in = currentIn;
            if (in != null && System.currentTimeMillis() - lastDataAt > READ_TIMEOUT_MS) {
                closeQuietly(in);
            }
        }
    }

    /** Pausa o download quando ele já está {@link #LOOKAHEAD_BYTES} à frente do VLC. */
    private void throttle() throws IOException {
        synchronized (lock) {
            while (!closed && watermark - (servedPos - base) > lookaheadBytes) {
                try {
                    lock.wait(200);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("interrompido");
                }
            }
        }
    }

    private void fail(String message) {
        synchronized (lock) {
            if (error == null && !closed) {
                error = message;
                lock.notifyAll();
            }
        }
    }

    private static void sleepQuiet(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void closeQuietly(InputStream in) {
        if (in == null) {
            return;
        }
        try {
            in.close();
        } catch (IOException | RuntimeException ignored) {
        }
    }

    private static void skipFully(InputStream in, long bytes) throws IOException {
        long left = bytes;
        byte[] scratch = new byte[CHUNK];
        while (left > 0) {
            long skipped = in.skip(left);
            if (skipped > 0) {
                left -= skipped;
                continue;
            }
            int n = in.read(scratch, 0, (int) Math.min(scratch.length, left));
            if (n < 0) {
                return;
            }
            left -= n;
        }
    }

    /**
     * Reinicia o download em {@code newBase} (seek para fora do trecho já
     * baixado). O cache é descartado e a conexão atual é cancelada (em segundo
     * plano, para não prender quem pediu o seek); o worker reconecta no novo ponto.
     */
    private void restartAt(long newBase) {
        long target = Math.max(0, newBase);
        InputStream toCancel;
        synchronized (lock) {
            if (closed) {
                return;
            }
            boolean covered = target >= base && target < base + watermark;
            boolean atEdge = target == base + watermark && !eof && error == null;
            if (covered || atEdge) {
                return;
            }
            base = target;
            watermark = 0;
            eof = false;
            error = null;
            servedPos = target;
            generation++;
            try {
                raf.setLength(0);
            } catch (IOException ignored) {
            }
            lock.notifyAll();
            toCancel = currentIn;
        }
        if (toCancel != null) {
            // Fechar o corpo cancela a conexão; se demorar, não pode prender o atendimento ao VLC.
            Thread.ofVirtual().name("palco-relay-cancel-" + name).start(() -> closeQuietly(toCancel));
        }
    }

    // ---------------------------------------------------------------- servir ao VLC

    /** Atende um pedido HTTP do VLC (GET/HEAD com {@code Range}). */
    void serve(HttpExchange ex) throws IOException {
        boolean head = "HEAD".equalsIgnoreCase(ex.getRequestMethod());
        long start = 0;
        long end = -1;
        String range = ex.getRequestHeaders().getFirst("Range");
        if (range != null) {
            long[] parsed = parseRange(range);
            if (parsed == null) {
                ex.getResponseHeaders().set("Content-Range", "bytes */" + Math.max(0, total()));
                ex.sendResponseHeaders(416, -1);
                ex.close();
                return;
            }
            start = parsed[0];
            end = parsed[1];
        }
        boolean needRestart;
        synchronized (lock) {
            if (closed) {
                ex.sendResponseHeaders(503, -1);
                ex.close();
                return;
            }
            needRestart = start < base || start > base + watermark;
        }
        Diag.log("relay", name + ": VLC pediu " + (range == null ? "o arquivo inteiro" : range)
                + (needRestart ? " (reiniciando o download no ponto)" : " (do buffer)"));
        if (needRestart) {
            restartAt(start);
        }
        long totalNow;
        long deadline = System.currentTimeMillis() + SERVE_WAIT_MS;
        synchronized (lock) {
            while (!closed && error == null && !eof && start >= base + watermark
                    && System.currentTimeMillis() < deadline) {
                try {
                    lock.wait(100);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            if (closed) {
                ex.sendResponseHeaders(503, -1);
                ex.close();
                return;
            }
            if (start >= base + watermark && (error != null || System.currentTimeMillis() >= deadline)) {
                ex.sendResponseHeaders(503, -1);
                ex.close();
                return;
            }
            totalNow = total;
        }
        var headers = ex.getResponseHeaders();
        headers.set("Content-Type", "application/octet-stream");
        headers.set("Accept-Ranges", "bytes");
        headers.set("Cache-Control", "no-store");
        headers.set("Connection", "close");
        long last;
        if (totalNow > 0) {
            if (start >= totalNow) {
                headers.set("Content-Range", "bytes */" + totalNow);
                ex.sendResponseHeaders(416, -1);
                ex.close();
                return;
            }
            last = end < 0 ? totalNow - 1 : Math.min(end, totalNow - 1);
            long len = last - start + 1;
            headers.set("Content-Range", "bytes " + start + "-" + last + "/" + totalNow);
            if (head) {
                // O HttpServer não manda Content-Length em HEAD quando o corpo é -1.
                headers.set("Content-Length", Long.toString(len));
                ex.sendResponseHeaders(range != null ? 206 : 200, -1);
                ex.close();
                return;
            }
            ex.sendResponseHeaders(range != null ? 206 : 200, len);
        } else {
            last = -1;
            ex.sendResponseHeaders(200, head ? -1 : 0);
            if (head) {
                ex.close();
                return;
            }
        }
        OutputStream out = ex.getResponseBody();
        byte[] buf = new byte[CHUNK];
        long pos = start;
        try {
            while (true) {
                long availableUpTo;
                boolean done;
                synchronized (lock) {
                    while (!closed && error == null && !eof && pos >= base + watermark) {
                        lock.wait(200);
                    }
                    if (closed || pos < base) {
                        break;
                    }
                    availableUpTo = base + watermark;
                    done = eof;
                }
                if (pos >= availableUpTo) {
                    // Acabou o que existe: fim real do arquivo ou o upstream falhou.
                    break;
                }
                long upto = last >= 0 ? Math.min(availableUpTo, last + 1) : availableUpTo;
                int n = (int) Math.min(CHUNK, upto - pos);
                synchronized (lock) {
                    if (pos < base || pos - base + n > watermark) {
                        break;
                    }
                    raf.seek(pos - base);
                    raf.readFully(buf, 0, n);
                    servedPos = pos + n;
                    lock.notifyAll();
                }
                out.write(buf, 0, n);
                pos += n;
                if (last >= 0 && pos > last) {
                    break;
                }
                if (done && pos >= availableUpTo) {
                    break;
                }
            }
            out.flush();
        } catch (IOException clientGone) {
            // O VLC fechou a conexão (seek, troca de vídeo, parada): normal.
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            try {
                ex.close();
            } catch (RuntimeException ignored) {
            }
        }
    }

    // ---------------------------------------------------------------- utilidades

    /** {@code bytes=0-} → {0, -1}; {@code bytes=100-199} → {100, 199}; inválido → null. */
    static long[] parseRange(String header) {
        if (header == null) {
            return null;
        }
        String value = header.trim();
        if (!value.startsWith("bytes=")) {
            return null;
        }
        String spec = value.substring(6);
        int comma = spec.indexOf(',');
        if (comma >= 0) {
            spec = spec.substring(0, comma);
        }
        int dash = spec.indexOf('-');
        if (dash < 0) {
            return null;
        }
        String from = spec.substring(0, dash).trim();
        String to = spec.substring(dash + 1).trim();
        try {
            if (from.isEmpty()) {
                return null; // sufixo (bytes=-N) não é usado pelo VLC
            }
            long start = Long.parseLong(from);
            long end = to.isEmpty() ? -1 : Long.parseLong(to);
            if (start < 0 || (end >= 0 && end < start)) {
                return null;
            }
            return new long[]{start, end};
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** {@code bytes 0-1023/12345} → {0, 1023, 12345}; total "*" ou ausente → -1. */
    static long[] parseContentRange(String header) {
        if (header == null) {
            return null;
        }
        String value = header.trim();
        if (value.startsWith("bytes ")) {
            value = value.substring(6).trim();
        }
        int slash = value.indexOf('/');
        if (slash < 0) {
            return null;
        }
        String rangePart = value.substring(0, slash).trim();
        String totalPart = value.substring(slash + 1).trim();
        int dash = rangePart.indexOf('-');
        if (dash < 0) {
            return null;
        }
        try {
            long start = Long.parseLong(rangePart.substring(0, dash).trim());
            long end = Long.parseLong(rangePart.substring(dash + 1).trim());
            long total = "*".equals(totalPart) ? -1 : Long.parseLong(totalPart);
            return new long[]{start, end, total};
        } catch (NumberFormatException e) {
            return null;
        }
    }

    @Override
    public void close() {
        InputStream c;
        synchronized (lock) {
            if (closed) {
                return;
            }
            closed = true;
            lock.notifyAll();
            c = currentIn;
        }
        closeQuietly(c);
        worker.interrupt();
        stallWatch.interrupt();
        try {
            worker.join(1_500);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        try {
            raf.close();
        } catch (IOException ignored) {
        }
        try {
            Files.deleteIfExists(file);
        } catch (IOException ignored) {
        }
    }
}
