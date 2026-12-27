package br.com.palco.media.relay;

import br.com.palco.core.Diag;
import br.com.palco.media.ResolvedStream;
import br.com.palco.media.resilience.HostCircuit;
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
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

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
 *   <li><b>início em paralelo</b> (hedged): se a primeira conexão não responder
 *       em {@link #hedgeDelayMs}, uma segunda é aberta ao mesmo tempo e vale a
 *       que entregar os primeiros bytes primeiro;</li>
 *   <li><b>troca de endereço</b>: cada faixa pode ter mais de um endereço para o
 *       mesmo formato; se um for recusado (403/404/410/416) ou cair, o próximo
 *       entra no lugar sem trocar de formato;</li>
 *   <li><b>re-resolução no meio da reprodução</b>: se todos os endereços
 *       falharem depois que o vídeo já começou (link expirado), a faixa pede ao
 *       {@link TrackRecovery} endereços novos para o mesmo vídeo e continua do
 *       ponto exato onde parou (o VLC não percebe);</li>
 *   <li><b>retomada transparente</b>: se a conexão cair, reconecta com
 *       {@code Range} do ponto onde parou;</li>
 *   <li><b>seek rápido</b>: um pedido {@code Range} para fora do trecho já
 *       baixado reinicia o download naquele ponto (sem baixar o meio);</li>
 *   <li><b>pré-carga</b>: os primeiros bytes que já estavam em disco (baixados
 *       enquanto o item anterior tocava) viram o começo do cache;</li>
 *   <li><b>leitura adiantada limitada</b> ({@link #LOOKAHEAD_BYTES}) para não
 *       encher o disco em vídeos longos, e medição da velocidade real de
 *       download para a qualidade adaptativa.</li>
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
    /** Reconexões seguidas sem nenhum byte novo antes de trocar de endereço/desistir. */
    private static final int MAX_RESUMES = 6;
    /** Quanto uma resposta ao VLC espera por bytes que ainda não chegaram do upstream. */
    private static final long SERVE_WAIT_MS = 15_000;
    /**
     * Depois deste tempo sem o primeiro byte, uma segunda conexão é aberta em
     * paralelo (início "hedged"). É curto de propósito: a regra do Palco é o
     * vídeo começar a tocar em até 1 s, então não dá para esperar 1,5 s por uma
     * conexão que pode estar travada. Os testes ajustam o valor.
     */
    static final long DEFAULT_HEDGE_DELAY_MS = 400;
    static volatile long hedgeDelayMs = DEFAULT_HEDGE_DELAY_MS;
    /** Quantas vezes, no máximo, a faixa pede endereços novos (re-resolução) no meio da reprodução. */
    private static final int MAX_REFRESHES = 2;

    /** Cliente HTTP compartilhado por todas as faixas (conexões HTTP/1.1, redirecionamentos seguidos). */
    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(CONNECT_TIMEOUT)
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    private final String name;
    private final boolean audio;
    /** Cabeçalhos HTTP repetidos em cada pedido ao servidor de vídeo (User-Agent do cliente do yt-dlp etc.). */
    private final Map<String, String> headers;
    private final Path file;
    /** Quem pede endereços novos se o link expirar no meio da reprodução (trocável: o show assume o relay da prévia). */
    private volatile TrackRecovery recovery;
    /** Disjuntores por servidor de vídeo (Fase D): alimentados com o que a faixa descobre sobre o upstream. */
    private volatile HostCircuit circuit;
    /** Endereço que a faixa está tentando agora (para o disjuntor do servidor). */
    private volatile String currentUrl = "";
    private final Object lock = new Object();

    // Estado protegido por lock.
    /** Endereços para o mesmo formato; o primeiro é o principal. */
    private List<String> urls;
    /** Índice do endereço em uso. */
    private int urlIndex;
    /** Quantas re-resoluções já foram pedidas. */
    private int refreshes;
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
    /**
     * O vídeo já começou a tocar (ao menos um byte foi entregue ao VLC alguma
     * vez). Não volta a {@code false} num seek: é o que distingue "falhou antes
     * de começar" (aí quem resolve de novo é o PlaybackService) de "falhou no
     * meio da reprodução, depois de um seek" (aí a própria faixa re-resolve).
     */
    private boolean started;
    /** Muda a cada reinício do download (seek); o worker descarta o que estava lendo. */
    private int generation;
    /** Velocidade medida (média móvel, bytes/s) e acumulador da janela atual. */
    private double speedBps;
    private long speedWindowStart = System.nanoTime();
    private long speedWindowBytes;

    private final RandomAccessFile raf;
    /** Corpo da resposta que está sendo lido agora (fechá-lo cancela a conexão). */
    private volatile InputStream currentIn;
    private volatile long lastDataAt;
    private final Thread worker;
    private final Thread stallWatch;

    /**
     * @param urls      endereços para o mesmo formato (o primeiro é o principal)
     * @param headers   cabeçalhos HTTP do link (do {@code http_headers} do yt-dlp; vazio = padrão de navegador)
     * @param file      arquivo de cache da faixa
     * @param recovery  como pedir endereços novos no meio da reprodução (pode ser null)
     * @param seed      arquivo com os primeiros bytes já baixados (pré-carga), ou null
     * @param knownTotal tamanho total informado pela URL (0 se desconhecido)
     */
    RelayTrack(String name, boolean audio, List<String> urls, Map<String, String> headers, Path file,
               TrackRecovery recovery, Path seed, long knownTotal) throws IOException {
        if (urls == null || urls.isEmpty()) {
            throw new IOException("faixa sem endereço");
        }
        this.name = name;
        this.audio = audio;
        this.urls = List.copyOf(urls);
        // O host do disjuntor já vale antes de a thread de download começar: uma
        // sessão fechada nos primeiros instantes precisa liberar o teste do
        // servidor certo (antes ficava vazio e o disjuntor meio aberto prendia).
        this.currentUrl = this.urls.get(0);
        this.headers = headersFor(headers);
        this.file = file;
        this.recovery = recovery;
        if (knownTotal > 0) {
            this.total = knownTotal;
        }
        Files.deleteIfExists(file);
        boolean seeded = false;
        if (seed != null) {
            try {
                if (Files.isRegularFile(seed) && Files.size(seed) > 0) {
                    Files.move(seed, file, StandardCopyOption.REPLACE_EXISTING);
                    seeded = true;
                }
            } catch (IOException e) {
                Diag.log("relay", name + ": pré-carga descartada (" + e.getMessage() + ")");
            }
        }
        this.raf = new RandomAccessFile(file.toFile(), "rw");
        if (seeded) {
            long size = raf.length();
            if (total > 0 && size > total) {
                size = total;
                raf.setLength(size);
            }
            watermark = size;
            servedPos = 0;
            Diag.log("relay", name + ": pré-carga aproveitada — " + kb(size) + " já no buffer");
        }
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

    /** Velocidade de download medida (bytes/s, média móvel); 0 enquanto nada chegou. */
    double speedBps() {
        synchronized (lock) {
            return speedBps;
        }
    }

    /** Bytes já baixados à frente do ponto que o VLC leu por último (o "buffer à frente"). */
    long aheadBytes() {
        synchronized (lock) {
            return Math.max(0, base + watermark - servedPos);
        }
    }

    String error() {
        synchronized (lock) {
            return error;
        }
    }

    /**
     * Troca quem pede endereços novos quando o link expira no meio da
     * reprodução. A faixa é a mesma (mesmo buffer, mesmo download): só muda o
     * dono — o show assume o relay que a prévia abriu.
     */
    void setRecovery(TrackRecovery recovery) {
        this.recovery = recovery;
    }

    /**
     * Liga a faixa ao disjuntor do servidor de vídeo: os primeiros bytes
     * fecham o disjuntor do endereço; uma falha sem nenhum byte (tempo
     * esgotado, conexão recusada, resposta inválida — não a recusa do link)
     * conta contra ele; fechar sem nada e sem erro libera o teste em andamento.
     */
    void setCircuit(HostCircuit circuit) {
        this.circuit = circuit;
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
        return String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0));
    }

    // ---------------------------------------------------------------- download

    /** Conexão aberta com o servidor de vídeo e qual endereço respondeu. */
    private record Conn(HttpResponse<InputStream> response, int urlIndex) {
    }

    private void run() {
        int resumes = 0;
        int seenGen = -1;
        boolean hedged = false;
        while (true) {
            long start;
            int gen;
            int idx;
            boolean allowHedge;
            synchronized (lock) {
                if (closed || eof || error != null) {
                    if (closed || error != null) {
                        return;
                    }
                }
                if (generation != seenGen) {
                    seenGen = generation;
                    resumes = 0;
                    hedged = false;
                }
                if (eof || (total > 0 && base + watermark >= total)) {
                    // Já temos o arquivo inteiro (pré-carga, fim do trecho ou o
                    // VLC pediu o fim do arquivo). O worker NÃO morre: fica
                    // esperando um seek (nova geração) para voltar a baixar.
                    eof = true;
                    lock.notifyAll();
                    while (!closed && generation == seenGen) {
                        try {
                            lock.wait(500);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            return;
                        }
                    }
                    if (closed) {
                        return;
                    }
                    continue;
                }
                start = base + watermark;
                gen = generation;
                idx = urlIndex;
                if (idx >= 0 && idx < urls.size()) {
                    currentUrl = urls.get(idx);
                }
                // Hedge na primeira conexão de cada geração (início, seek ou
                // retomada da pré-carga): se a principal travar, a segunda
                // entrega os bytes e o buffer não fica parado esperando.
                allowHedge = !hedged;
                if (allowHedge) {
                    hedged = true;
                }
            }
            InputStream in = null;
            long attemptAt = System.nanoTime();
            try {
                Conn conn = open(start, idx, allowHedge);
                HttpResponse<InputStream> response = conn.response();
                in = response.body();
                lastDataAt = System.currentTimeMillis();
                currentIn = in;
                int code = response.statusCode();
                Diag.log("relay", name + ": servidor de vídeo respondeu HTTP " + code + " em "
                        + (System.nanoTime() - attemptAt) / 1_000_000 + " ms (a partir de " + start
                        + (conn.urlIndex() != idx ? ", endereço alternativo" : "") + ")");
                if (code != 206 && code != 200) {
                    closeQuietly(in);
                    in = null;
                    currentIn = null;
                    String msg = "HTTP " + code;
                    if (code == 403 || code == 404 || code == 410 || code == 416) {
                        if (code == 416) {
                            // 416 no ponto onde o nosso cache termina: o arquivo
                            // acabou ali (ex.: a pré-carga já trouxe a faixa de
                            // áudio inteira e o total ainda era desconhecido).
                            long end = totalFrom416(response, start);
                            synchronized (lock) {
                                if (total <= 0 && end > 0) {
                                    total = end;
                                }
                            }
                            if (finishedByTotal(start)) {
                                continue; // fim do arquivo: o laço espera um seek
                            }
                        }
                        if (recover("servidor de vídeo recusou o link (" + msg + ")", gen)) {
                            continue;
                        }
                        return;
                    }
                    if (++resumes > MAX_RESUMES) {
                        if (recover("servidor de vídeo respondeu " + msg, gen)) {
                            continue;
                        }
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
                                    flushSpeed(true); // fim do arquivo: fecha a janela mesmo num download muito rápido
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
                        HostCircuit c = circuit;
                        if (c != null) {
                            c.recordSuccess(currentUrl);
                        }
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
                            noteBytes(n);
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
                    if (recover("conexão com o vídeo caiu: " + e.getMessage(), gen)) {
                        continue;
                    }
                    return;
                }
                sleepQuiet(200L * resumes);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (RuntimeException e) {
                if (++resumes > MAX_RESUMES) {
                    if (recover("falha ao baixar o vídeo: " + e, gen)) {
                        continue;
                    }
                    return;
                }
                sleepQuiet(200L * resumes);
            } finally {
                currentIn = null;
                closeQuietly(in);
            }
        }
    }

    /** Acumula a velocidade medida (chamado com lock). */
    private void noteBytes(int n) {
        speedWindowBytes += n;
        if (System.nanoTime() - speedWindowStart >= 500_000_000L) {
            flushSpeed();
        }
    }

    /** Fecha a janela de medição e atualiza a média móvel da velocidade (chamado com lock). */
    private void flushSpeed() {
        flushSpeed(false);
    }

    /**
     * Fecha a janela de medição e atualiza a média móvel da velocidade (chamado com lock).
     * A janela periódica ignora intervalos menores que 2 ms (ruído); no fim do arquivo
     * ({@code force}) qualquer intervalo positivo vale, para um download curto e rápido
     * ainda ter velocidade medida.
     */
    private void flushSpeed(boolean force) {
        long now = System.nanoTime();
        long elapsed = now - speedWindowStart;
        if (speedWindowBytes > 0 && (elapsed > 2_000_000L || (force && elapsed > 0))) {
            double inst = speedWindowBytes / (elapsed / 1_000_000_000.0);
            speedBps = speedBps <= 0 ? inst : speedBps * 0.55 + inst * 0.45;
        }
        speedWindowBytes = 0;
        speedWindowStart = now;
    }

    /** O servidor respondeu 416 porque o trecho pedido começa no fim do arquivo? */
    private boolean finishedByTotal(long start) {
        synchronized (lock) {
            if (total > 0 && start >= total) {
                eof = true;
                lock.notifyAll();
                return true;
            }
            return false;
        }
    }

    /** Tamanho total informado no 416 ({@code Content-Range: bytes *}{@code /N}); senão, o próprio ponto pedido. */
    private static long totalFrom416(HttpResponse<?> response, long start) {
        String cr = response.headers().firstValue("content-range").orElse(null);
        if (cr != null) {
            int slash = cr.lastIndexOf('/');
            if (slash > 0) {
                try {
                    long t = Long.parseLong(cr.substring(slash + 1).trim());
                    if (t > 0) {
                        return t;
                    }
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return start;
    }

    private HttpRequest request(String url, long start) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url)).timeout(RESPONSE_TIMEOUT).GET();
        boolean accept = false;
        for (Map.Entry<String, String> e : headers.entrySet()) {
            builder.header(e.getKey(), e.getValue());
            if ("accept".equalsIgnoreCase(e.getKey())) {
                accept = true;
            }
        }
        if (!accept) {
            builder.header("Accept", "*/*");
        }
        builder.header("Accept-Encoding", "identity");
        builder.header("Range", "bytes=" + start + "-");
        return builder.build();
    }

    /** Cabeçalhos que o pedido repete; o HttpClient não deixa definir Range/Accept-Encoding nem os proibidos. */
    private static final java.util.Set<String> OWN_HEADERS = java.util.Set.of("host", "content-length", "connection",
            "upgrade", "expect", "range", "accept-encoding");

    /** Normaliza os cabeçalhos do link (sem os que o próprio pedido define) e garante User-Agent/Referer. */
    static Map<String, String> headersFor(Map<String, String> source) {
        Map<String, String> out = new java.util.LinkedHashMap<>();
        if (source != null) {
            for (Map.Entry<String, String> e : source.entrySet()) {
                if (e.getKey() == null || e.getKey().isBlank() || e.getValue() == null || e.getValue().isBlank()) {
                    continue;
                }
                if (OWN_HEADERS.contains(e.getKey().trim().toLowerCase(java.util.Locale.ROOT))) {
                    continue;
                }
                out.put(e.getKey().trim(), e.getValue());
            }
        }
        boolean ua = false;
        boolean ref = false;
        for (String name : out.keySet()) {
            if ("user-agent".equalsIgnoreCase(name)) {
                ua = true;
            } else if ("referer".equalsIgnoreCase(name)) {
                ref = true;
            }
        }
        if (!ua) {
            out.put("User-Agent", MediaRelay.BROWSER_USER_AGENT);
        }
        if (!ref) {
            out.put("Referer", MediaRelay.YOUTUBE_REFERRER);
        }
        return java.util.Collections.unmodifiableMap(out);
    }

    private String urlAt(int index) {
        synchronized (lock) {
            return urls.get(Math.max(0, Math.min(index, urls.size() - 1)));
        }
    }

    /** Próximo endereço diferente do atual, ou -1 quando não há outro. */
    private int alternateIndex(int current) {
        synchronized (lock) {
            if (urls.size() < 2) {
                return -1;
            }
            return (current + 1) % urls.size();
        }
    }

    /**
     * Abre a conexão de download. Com {@code allowHedge}, a primeira conexão é
     * disparada e, se não responder em {@link #hedgeDelayMs}, uma segunda é
     * aberta em paralelo (no endereço alternativo, se houver; senão no mesmo) —
     * vale a que responder primeiro e a outra é fechada.
     */
    private Conn open(long start, int idx, boolean allowHedge) throws IOException, InterruptedException {
        String url = urlAt(idx);
        long t0 = System.nanoTime();
        if (!allowHedge) {
            return new Conn(CLIENT.send(request(url, start), HttpResponse.BodyHandlers.ofInputStream()), idx);
        }
        int alt = alternateIndex(idx);
        String altUrl = alt >= 0 ? urlAt(alt) : url;
        CompletableFuture<HttpResponse<InputStream>> first =
                CLIENT.sendAsync(request(url, start), HttpResponse.BodyHandlers.ofInputStream());
        try {
            HttpResponse<InputStream> r = first.get(hedgeDelayMs, TimeUnit.MILLISECONDS);
            Diag.log("relay", name + ": conexão principal respondeu em "
                    + (System.nanoTime() - t0) / 1_000_000 + " ms");
            return new Conn(r, idx);
        } catch (TimeoutException slow) {
            Diag.log("relay", name + ": sem resposta em " + hedgeDelayMs + " ms — abrindo uma segunda conexão em paralelo");
        } catch (ExecutionException failed) {
            // A principal falhou antes do prazo: tenta o alternativo (ou a mesma) na hora.
            String why = failed.getCause() == null ? String.valueOf(failed) : failed.getCause().toString();
            Diag.log("relay", name + ": conexão principal falhou (" + why + ") — tentando o endereço alternativo");
            int used = alt >= 0 ? alt : idx;
            Conn conn = new Conn(CLIENT.send(request(altUrl, start), HttpResponse.BodyHandlers.ofInputStream()), used);
            preferUrl(used, idx);
            return conn;
        }
        CompletableFuture<HttpResponse<InputStream>> second =
                CLIENT.sendAsync(request(altUrl, start), HttpResponse.BodyHandlers.ofInputStream());
        int secondIdx = alt >= 0 ? alt : idx;
        // Vence a primeira resposta BOA (200/206). Um 403/5xx que chegue antes
        // não pode ganhar de uma resposta boa que está a caminho: ele só é usado
        // se as duas conexões terminarem sem nenhuma resposta boa (aí o worker
        // troca de endereço ou re-resolve, como faria com a resposta da principal).
        CompletableFuture<Conn> good = new CompletableFuture<>();
        CompletableFuture<Conn> firstBad = new CompletableFuture<>();
        CompletableFuture<Void> bothDone = new CompletableFuture<>();
        CompletableFuture<Throwable> firstFailure = new CompletableFuture<>();
        AtomicInteger pending = new AtomicInteger(2);
        trackHedge(first, idx, good, firstBad, bothDone, pending, firstFailure);
        trackHedge(second, secondIdx, good, firstBad, bothDone, pending, firstFailure);
        try {
            CompletableFuture.anyOf(good, bothDone).get(RESPONSE_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            if (good.isDone()) {
                Conn win = good.get();
                closeWhenDone(first, win.response());
                closeWhenDone(second, win.response());
                Diag.log("relay", name + ": segunda conexão venceu em " + (System.nanoTime() - t0) / 1_000_000
                        + " ms (endereço " + (win.urlIndex() == idx ? "principal" : "alternativo") + ")");
                preferUrl(win.urlIndex(), idx);
                return win;
            }
            if (firstBad.isDone()) {
                Conn win = firstBad.get();
                closeWhenDone(first, win.response());
                closeWhenDone(second, win.response());
                Diag.log("relay", name + ": as duas conexões responderam, a primeira foi HTTP "
                        + win.response().statusCode() + " (endereço "
                        + (win.urlIndex() == idx ? "principal" : "alternativo") + ")");
                return win;
            }
            closeWhenDone(first, null);
            closeWhenDone(second, null);
            Throwable why = firstFailure.getNow(null);
            throw new IOException("não foi possível conectar ao servidor de vídeo (as duas conexões falharam"
                    + (why == null ? "" : ": " + why) + ")");
        } catch (TimeoutException e) {
            closeWhenDone(first, null);
            closeWhenDone(second, null);
            throw new IOException("servidor de vídeo não respondeu em " + RESPONSE_TIMEOUT.toSeconds() + " s");
        } catch (ExecutionException e) {
            closeWhenDone(first, null);
            closeWhenDone(second, null);
            Throwable cause = e.getCause();
            if (cause instanceof IOException io) {
                throw io;
            }
            throw new IOException("falha ao conectar ao servidor de vídeo: " + cause);
        }
    }

    /** Anota o resultado de uma das conexões do hedge (boa, com erro, ou falha). */
    private void trackHedge(CompletableFuture<HttpResponse<InputStream>> f, int urlIndex,
                            CompletableFuture<Conn> good, CompletableFuture<Conn> firstBad,
                            CompletableFuture<Void> bothDone, AtomicInteger pending,
                            CompletableFuture<Throwable> firstFailure) {
        f.whenComplete((r, e) -> {
            if (r != null) {
                int code = r.statusCode();
                if (code == 200 || code == 206) {
                    good.complete(new Conn(r, urlIndex));
                } else {
                    firstBad.complete(new Conn(r, urlIndex));
                }
            } else if (e != null) {
                firstFailure.complete(e);
            }
            if (pending.decrementAndGet() == 0) {
                bothDone.complete(null);
            }
        });
    }

    /** Passa a usar o endereço que respondeu (as próximas retomadas vão direto nele). */
    private void preferUrl(int used, int expected) {
        if (used == expected) {
            return;
        }
        synchronized (lock) {
            if (!closed && urlIndex == expected && used >= 0 && used < urls.size()) {
                urlIndex = used;
                Diag.log("relay", name + ": usando o endereço alternativo " + (used + 1) + " de " + urls.size()
                        + " nas próximas retomadas");
            }
        }
    }

    private static void closeWhenDone(CompletableFuture<HttpResponse<InputStream>> future, HttpResponse<InputStream> keep) {
        future.whenComplete((r, e) -> {
            if (r != null && r != keep) {
                closeQuietly(r.body());
            }
        });
    }

    /**
     * Recusa definitiva (403/404/410/416) ou quedas demais: tenta o próximo
     * endereço do mesmo formato; esgotados, pede endereços novos ao
     * {@link TrackRecovery} (se o vídeo já começou); senão marca o erro.
     * Devolve {@code true} quando o worker deve continuar tentando.
     */
    private boolean recover(String reason, int gen) {
        int refreshesNow;
        boolean midPlay;
        synchronized (lock) {
            if (closed || error != null) {
                return false;
            }
            if (generation != gen) {
                return true; // seek pedido no meio: o laço reconecta no novo ponto
            }
            if (urlIndex + 1 < urls.size()) {
                urlIndex++;
                Diag.log("relay", name + ": " + reason + " — trocando para o endereço alternativo " + (urlIndex + 1)
                        + " de " + urls.size());
                return true;
            }
            refreshesNow = refreshes;
            // "No meio da reprodução" = já houve reprodução (mesmo que o buffer
            // tenha sido descartado por um seek para o início) ou já há bytes
            // em cache (pré-carga).
            midPlay = started || base + watermark > 0;
        }
        TrackRecovery rec = recovery;
        if (rec != null && midPlay && refreshesNow < MAX_REFRESHES) {
            Diag.log("relay", name + ": " + reason + " — pedindo endereços novos para o mesmo vídeo (re-resolução "
                    + (refreshesNow + 1) + ")");
            ResolvedStream fresh = null;
            try {
                fresh = rec.refresh();
            } catch (Exception e) {
                Diag.log("relay", name + ": não foi possível re-resolver o vídeo: " + e.getMessage());
            }
            if (fresh != null && !fresh.local()) {
                List<String> candidates = candidatesFor(fresh, audio);
                synchronized (lock) {
                    if (closed) {
                        return false;
                    }
                    if (generation != gen) {
                        return true;
                    }
                    if (!candidates.isEmpty()) {
                        urls = List.copyOf(candidates);
                        urlIndex = 0;
                        refreshes = refreshesNow + 1;
                        if (total <= 0 && fresh.totalBytes() > 0) {
                            total = fresh.totalBytes();
                        }
                        Diag.log("relay", name + ": " + candidates.size() + " endereço(s) novo(s) — retomando de "
                                + (base + watermark));
                        lock.notifyAll();
                        return true;
                    }
                }
            }
        }
        fail(reason);
        return false;
    }

    /** Endereços de uma faixa (principal + alternativos) para um stream resolvido. */
    static List<String> candidatesFor(ResolvedStream stream, boolean audio) {
        List<String> out = new ArrayList<>();
        addUrl(out, audio ? stream.audioUrl() : stream.mediaUrl());
        List<String> alts = audio ? stream.audioAlternates() : stream.mediaAlternates();
        if (alts != null) {
            for (String u : alts) {
                addUrl(out, u);
            }
        }
        return out;
    }

    private static void addUrl(List<String> out, String url) {
        if (url != null && !url.isBlank() && !out.contains(url)) {
            out.add(url);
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
        boolean waited = false;
        synchronized (lock) {
            while (!closed && watermark - (servedPos - base) > lookaheadBytes) {
                waited = true;
                try {
                    lock.wait(200);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("interrompido");
                }
            }
            if (waited) {
                // O tempo parado (buffer cheio) não conta como lentidão da rede.
                speedWindowStart = System.nanoTime();
                speedWindowBytes = 0;
            }
        }
    }

    private void fail(String message) {
        boolean hostFailed;
        synchronized (lock) {
            if (error == null && !closed) {
                error = message;
                lock.notifyAll();
            } else {
                return;
            }
            // Nada foi entregue e a causa não é a recusa do link (403/404/410/416,
            // que a escada de acesso trata): quem falhou foi o servidor.
            hostFailed = base + watermark == 0 && message != null && !message.contains("recusou o link");
        }
        HostCircuit c = circuit;
        if (hostFailed && c != null) {
            c.recordFailure(currentUrl);
            Diag.log("relay", name + ": servidor " + c.describe(currentUrl));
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
            // Depois de um erro fatal o worker já terminou: não há quem baixe
            // no novo ponto. Limpar o erro aqui faria o VLC esperar
            // SERVE_WAIT_MS por bytes que nunca viriam; o erro fica, e o
            // atendimento responde 503 na hora (quem reabre é o PlaybackService).
            if (closed || error != null) {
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
            servedPos = target;
            generation++;
            speedWindowStart = System.nanoTime();
            speedWindowBytes = 0;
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
        boolean beyondEnd;
        synchronized (lock) {
            if (closed) {
                ex.sendResponseHeaders(503, -1);
                ex.close();
                return;
            }
            // O VLC costuma sondar o fim do arquivo (índice do MP4): responder
            // 416 direto, sem jogar fora o buffer que já foi baixado.
            beyondEnd = total > 0 && start >= total;
            needRestart = !beyondEnd && (start < base || start > base + watermark);
        }
        Diag.log("relay", name + ": player pediu " + (range == null ? "o arquivo inteiro" : range)
                + (needRestart ? " (reiniciando o download no ponto)" : " (do buffer)"));
        if (needRestart) {
            restartAt(start);
        }
        long totalNow;
        long deadline = System.currentTimeMillis() + SERVE_WAIT_MS;
        synchronized (lock) {
            while (!beyondEnd && !closed && error == null && !eof && start >= base + watermark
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
            if (!beyondEnd && start >= base + watermark && (error != null || System.currentTimeMillis() >= deadline)) {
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
                    started = true;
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
        close(false);
    }

    /**
     * Fecha a faixa. Com {@code keepFile}, o arquivo do buffer não é apagado:
     * quem chamou fica com ele (o {@link BufferStore} guarda o buffer dos
     * vídeos que continuam na Fila).
     */
    void close(boolean keepFile) {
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
        if (!keepFile) {
            try {
                Files.deleteIfExists(file);
            } catch (IOException ignored) {
            }
        }
        HostCircuit hc = circuit;
        if (hc != null) {
            boolean nothing;
            synchronized (lock) {
                nothing = base + watermark == 0 && error == null;
            }
            if (nothing) {
                String url = currentUrl;
                if (url == null || url.isBlank()) {
                    url = urls.get(0);
                }
                hc.abandon(url); // fechou sem resposta: libera o teste do disjuntor
            }
        }
    }

    /** Arquivo do buffer desta faixa (válido depois de {@link #close(boolean)} com keepFile). */
    Path file() {
        return file;
    }

    /** Ponto (byte) do arquivo upstream em que o arquivo local começa. */
    long baseOffset() {
        synchronized (lock) {
            return base;
        }
    }

    /** Quantos bytes há no arquivo local (a partir de {@link #baseOffset()}). */
    long buffered() {
        synchronized (lock) {
            return watermark;
        }
    }
}
