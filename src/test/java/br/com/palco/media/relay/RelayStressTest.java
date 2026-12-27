package br.com.palco.media.relay;

import br.com.palco.media.ResolvedStream;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Teste de estresse do relay local (Fases 1 e 2) com as técnicas que costumam
 * achar defeito de verdade:
 * <ul>
 *   <li><b>fuzz com injeção de falhas</b>: o servidor de vídeo falso sorteia
 *       (por semente) recusas, cortes, atrasos e erros 5xx; o cliente sorteia
 *       leituras (Range) e o oráculo é o arquivo original — todo byte entregue
 *       ao VLC tem de ser idêntico ao do arquivo naquele offset;</li>
 *   <li><b>concorrência</b>: vários leitores ao mesmo tempo, seek no meio da
 *       leitura, fechamento no meio do download;</li>
 *   <li><b>vazamento</b>: abrir/fechar muitas vezes não pode deixar arquivo
 *       temporário nem descritor de arquivo para trás.</li>
 * </ul>
 */
class RelayStressTest {

    @TempDir
    Path tempDir;

    private final List<Flaky> upstreams = new ArrayList<>();
    private MediaRelay relay;

    @BeforeEach
    void setUp() throws Exception {
        RelayTrack.lookaheadBytes = 512 * 1024;
        RelayTrack.hedgeDelayMs = 150;
        relay = new MediaRelay(tempDir.resolve("tmp"));
    }

    @AfterEach
    void tearDown() {
        RelayTrack.lookaheadBytes = RelayTrack.LOOKAHEAD_BYTES;
        RelayTrack.hedgeDelayMs = RelayTrack.DEFAULT_HEDGE_DELAY_MS;
        if (relay != null) {
            relay.close();
        }
        for (Flaky u : upstreams) {
            u.close();
        }
    }

    // ------------------------------------------------------------------ utilidades

    private static byte[] bytes(int size, long seed) {
        byte[] data = new byte[size];
        new Random(seed).nextBytes(data);
        return data;
    }

    private Flaky flaky(byte[] data) throws IOException {
        Flaky u = new Flaky(data);
        upstreams.add(u);
        return u;
    }

    private static ResolvedStream stream(Flaky primary, List<Flaky> alts, Flaky audio, long total, String key) {
        List<String> mediaAlt = new ArrayList<>();
        if (alts != null) {
            for (Flaky f : alts) {
                mediaAlt.add(f.url());
            }
        }
        return new ResolvedStream(primary.url(), audio == null ? null : audio.url(), null, "estresse", total, key,
                mediaAlt, List.of());
    }

    private record Response(int status, byte[] body) {
    }

    private static Response get(String url, String range, int readTimeoutMs) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) URI.create(url).toURL().openConnection();
        conn.setConnectTimeout(3_000);
        conn.setReadTimeout(readTimeoutMs);
        if (range != null) {
            conn.setRequestProperty("Range", range);
        }
        conn.setRequestProperty("User-Agent", "VLC/3.0.21 LibVLC/3.0.21");
        try {
            int status = conn.getResponseCode();
            InputStream in = status < 400 ? conn.getInputStream() : conn.getErrorStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            if (in != null) {
                byte[] buf = new byte[32 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                }
                in.close();
            }
            return new Response(status, out.toByteArray());
        } finally {
            conn.disconnect();
        }
    }

    private static Response get(String url, String range) throws IOException {
        return get(url, range, 15_000);
    }

    /** Prefixo de {@code got} é igual a {@code data[from..]}? */
    private static void assertPrefix(byte[] data, long from, byte[] got, String what) {
        int len = got.length;
        assertTrue(from + len <= data.length, what + ": passou do fim do arquivo");
        assertArrayEquals(Arrays.copyOfRange(data, (int) from, (int) from + len), got, what);
    }

    // ------------------------------------------- 1. fuzz com injeção de falhas

    /**
     * Para cada semente: sorteia o arquivo, o perfil de defeitos dos servidores
     * e uma sequência de leituras (inclusive além do fim do arquivo). No fim,
     * lê o arquivo inteiro. O oráculo é o próprio arquivo: nenhum byte pode
     * chegar trocado, nenhum pedido pode travar (prazo curto) e a sessão não
     * pode terminar com erro quando há um servidor bom.
     */
    @Test
    void fuzzLeiturasAleatoriasComFalhasAleatoriasEntregamSempreOsBytesCertos() throws Exception {
        for (int iter = 0; iter < 24; iter++) {
            long seed = 5000 + iter;
            Random rnd = new Random(seed);
            byte[] data = bytes(120_000 + rnd.nextInt(420_000), seed);
            int profile = iter % 4;
            Flaky primary = flaky(data);
            Flaky alternate = flaky(data);
            Flaky recovery = flaky(data);
            AtomicInteger recoveryCalls = new AtomicInteger();
            int expectedRecoveries = 0;

            switch (profile) {
                case 0 -> {
                    // 0: a principal recusa as primeiras requisições e depois funciona.
                    primary.failFirstRequests = 1 + rnd.nextInt(3);
                    primary.failStatus = rnd.nextBoolean() ? 403 : 503;
                }
                case 1 -> {
                    // 1: a principal está morta (403 sempre); o alternativo funciona.
                    primary.failFirstRequests = 1_000_000;
                    primary.failStatus = 403;
                }
                case 2 -> {
                    // 2: a principal expira depois de X bytes e o alternativo já
                    // está expirado; só a re-resolução (servidor novo) salva.
                    long limit = 60_000 + rnd.nextInt(120_000);
                    primary.expireAfterBytes = limit;
                    alternate.expireAfterBytes = 0;
                    expectedRecoveries = 1;
                }
                default -> {
                    // 3: a principal corta a conexão a cada N bytes (sem recusar).
                    primary.dropEveryBytes = 40_000 + rnd.nextInt(120_000);
                    primary.dropFirstAt = 20_000 + rnd.nextInt(40_000);
                }
            }
            if (rnd.nextInt(3) == 0) {
                primary.headerDelayMs = 1 + rnd.nextInt(350); // às vezes dispara o hedge
            }

            TrackRecovery rec = () -> {
                recoveryCalls.incrementAndGet();
                return new ResolvedStream(recovery.url(), null, null, "estresse", data.length, null,
                        List.of(alternate.url()), List.of());
            };
            String key = "fuzz-" + seed;
            RelaySession session = relay.open(stream(primary, List.of(alternate), null, data.length, key), rec);
            String url = session.videoUrl();
            try {
                assertTrue(session.awaitReady(4_000),
                        "semente " + seed + ": não ficou pronto — erro: " + session.error());

                // Leituras sorteadas: começo no meio, pedaço no meio, além do fim.
                for (int k = 0; k < 6; k++) {
                    int start = rnd.nextInt(data.length + 20_000);
                    Response r;
                    if (start >= data.length) {
                        r = get(url, "bytes=" + start + "-", 4_000);
                        assertEquals(416, r.status, "semente " + seed + ": além do fim deve dar 416");
                        continue;
                    }
                    if (rnd.nextBoolean()) {
                        int end = start + rnd.nextInt(90_000);
                        r = get(url, "bytes=" + start + "-" + end, 8_000);
                        assertEquals(206, r.status, "semente " + seed + ": Range " + start + "-" + end);
                        assertPrefix(data, start, r.body, "semente " + seed + " Range " + start + "-" + end);
                    } else {
                        r = get(url, "bytes=" + start + "-", 15_000);
                        assertEquals(206, r.status, "semente " + seed + ": Range " + start + "-");
                        assertPrefix(data, start, r.body, "semente " + seed + " Range " + start + "-");
                    }
                }

                // No fim, o arquivo inteiro do começo ao fim.
                Response full = get(url, "bytes=0-", 20_000);
                assertEquals(206, full.status, "semente " + seed + ": leitura final");
                assertArrayEquals(data, full.body, "semente " + seed + ": arquivo inteiro");
                assertNull(session.error(), "semente " + seed + ": não pode terminar com erro (perfil " + profile + ")");
                assertEquals(expectedRecoveries, recoveryCalls.get(),
                        "semente " + seed + ": re-resoluções inesperadas (perfil " + profile + ")");
            } finally {
                session.close();
            }
        }
    }

    // ------------------------------------------- 2. concorrência

    @Test
    void tresLeitoresEmParaleloRecebemOArquivoInteiro() throws Exception {
        byte[] data = bytes(700_000, 91);
        Flaky up = flaky(data);
        RelaySession session = relay.open(stream(up, null, null, data.length, null));
        assertTrue(session.awaitReady(3_000));
        ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
            List<Future<Response>> futures = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                final int from = i * 100_000;
                futures.add(pool.submit(() -> get(session.videoUrl(), "bytes=" + from + "-")));
            }
            for (int i = 0; i < 3; i++) {
                Response r = futures.get(i).get(30, TimeUnit.SECONDS);
                assertEquals(206, r.status);
                assertArrayEquals(Arrays.copyOfRange(data, i * 100_000, data.length), r.body,
                        "leitor " + i + " recebeu bytes trocados");
            }
        } finally {
            pool.shutdownNow();
            session.close();
        }
    }

    @Test
    void seeksNoMeioDaLeituraNaoEntregamBytesErrados() throws Exception {
        byte[] data = bytes(900_000, 92);
        Flaky up = flaky(data);
        up.chunkDelayMs = 1;
        RelaySession session = relay.open(stream(up, null, null, data.length, null));
        assertTrue(session.awaitReady(3_000));
        AtomicBoolean stop = new AtomicBoolean();
        AtomicInteger checked = new AtomicInteger();
        java.util.concurrent.atomic.AtomicReference<Throwable> readerError =
                new java.util.concurrent.atomic.AtomicReference<>();
        Thread reader = new Thread(() -> {
            // Leitor "lento": consome o começo em pedaços e pode ser cortado por seeks.
            try {
                HttpURLConnection conn = (HttpURLConnection) URI.create(session.videoUrl()).toURL().openConnection();
                conn.setConnectTimeout(3_000);
                conn.setReadTimeout(10_000);
                conn.setRequestProperty("Range", "bytes=0-");
                int status = conn.getResponseCode();
                if (status != 206) {
                    return;
                }
                InputStream in = conn.getInputStream();
                byte[] buf = new byte[16 * 1024];
                long pos = 0;
                int n;
                while (!stop.get() && (n = in.read(buf)) > 0) {
                    for (int i = 0; i < n; i++) {
                        if (buf[i] != data[(int) pos + i]) {
                            throw new AssertionError("byte errado no leitor lento em " + (pos + i));
                        }
                    }
                    pos += n;
                    checked.addAndGet(n);
                }
                in.close();
                conn.disconnect();
            } catch (IOException ignored) {
                // corte por seek: normal
            } catch (Throwable t) {
                readerError.set(t);
            }
        }, "leitor-lento");
        reader.start();
        Random rnd = new Random(92);
        try {
            for (int k = 0; k < 12; k++) {
                Thread.sleep(30);
                int start = rnd.nextInt(data.length - 20_000);
                int end = start + 10_000 + rnd.nextInt(20_000);
                Response r = get(session.videoUrl(), "bytes=" + start + "-" + end, 10_000);
                assertEquals(206, r.status, "seek " + k);
                assertArrayEquals(Arrays.copyOfRange(data, start, end + 1), r.body, "seek " + k);
            }
            Response full = get(session.videoUrl(), "bytes=0-", 20_000);
            assertEquals(206, full.status);
            assertArrayEquals(data, full.body, "leitura final depois da rajada de seeks");
            assertNull(session.error());
        } finally {
            stop.set(true);
            reader.join(5_000);
            session.close();
        }
        assertTrue(checked.get() > 0, "o leitor lento deveria ter lido algo");
        assertTrue(!reader.isAlive(), "o leitor lento não pode ficar preso depois do fechamento");
        assertNull(readerError.get(), "o leitor lento viu bytes errados: " + readerError.get());
    }

    @Test
    void fecharNoMeioDoDownloadSoltaTudoRapido() throws Exception {
        byte[] data = bytes(2_000_000, 93);
        Flaky up = flaky(data);
        up.chunkDelayMs = 5;
        RelaySession session = relay.open(stream(up, null, null, data.length, null));
        assertTrue(session.awaitReady(3_000));
        Thread reader = new Thread(() -> {
            try {
                get(session.videoUrl(), "bytes=0-", 15_000);
            } catch (IOException ignored) {
            }
        });
        reader.start();
        Thread.sleep(150);
        long t0 = System.currentTimeMillis();
        session.close();
        long closeMs = System.currentTimeMillis() - t0;
        reader.join(5_000);
        assertTrue(!reader.isAlive(), "o leitor não pode ficar preso depois do fechamento");
        assertTrue(closeMs < 2_500, "fechar não pode demorar (" + closeMs + " ms)");
    }

    // ------------------------------------------- 3. vazamentos

    @Test
    void abrirEFecharMuitasVezesNaoDeixaArquivoNemDescritorParaTras() throws Exception {
        byte[] data = bytes(300_000, 94);
        Flaky up = flaky(data);
        int fdsBefore = countFds();
        for (int i = 0; i < 25; i++) {
            RelaySession session = relay.open(stream(up, null, null, data.length, null));
            assertTrue(session.awaitReady(3_000), "ciclo " + i);
            if (i % 5 == 0) {
                assertEquals(206, get(session.videoUrl(), "bytes=0-1000").status);
            }
            session.close();
        }
        // Dá um instante para os fechamentos assíncronos terminarem.
        long deadline = System.currentTimeMillis() + 3_000;
        long left;
        while (System.currentTimeMillis() < deadline) {
            left = countFiles(tempDir.resolve("tmp").resolve("relay"));
            if (left == 0) {
                break;
            }
            Thread.sleep(50);
        }
        assertEquals(0, countFiles(tempDir.resolve("tmp").resolve("relay")),
                "nenhum arquivo do relay pode sobrar depois de fechar");
        int fdsAfter = countFds();
        assertTrue(fdsAfter - fdsBefore < 15,
                "descritores de arquivo vazaram: antes " + fdsBefore + ", depois " + fdsAfter);
    }

    private static long countFiles(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) {
            return 0;
        }
        try (Stream<Path> s = Files.list(dir)) {
            return s.filter(Files::isRegularFile).count();
        }
    }

    private static int countFds() {
        Path fd = Path.of("/proc/self/fd");
        if (!Files.isDirectory(fd)) {
            return 0;
        }
        try (Stream<Path> s = Files.list(fd)) {
            return (int) s.count();
        } catch (IOException e) {
            return 0;
        }
    }

    // ------------------------------------------- 4. pré-carga sob estresse

    @Test
    void abrirNoMeioDaPreCargaAproveitaOPrefixoSemCorromperOArquivo() throws Exception {
        byte[] data = bytes(400_000, 95);
        // A pré-carga lê devagar (o vídeo anterior ainda está tocando); o
        // próximo item começa antes de ela terminar: o take() corre com o
        // download em andamento e o relay tem de continuar do prefixo.
        for (int i = 0; i < 4; i++) {
            Flaky origem = flaky(data);
            origem.chunkDelayMs = 2;
            String key = "meio@1080#" + i;
            ResolvedStream prefetchStream = stream(origem, null, null, data.length, key);
            relay.prefetch().start(prefetchStream.cacheKey(), prefetchStream, 350_000);
            Thread.sleep(40 + i * 25);
            Flaky bom = flaky(data);
            RelaySession session = relay.open(stream(bom, null, null, data.length, key));
            assertTrue(session.awaitReady(3_000), "ciclo " + i);
            Response full = get(session.videoUrl(), "bytes=0-", 15_000);
            assertEquals(206, full.status, "ciclo " + i);
            assertArrayEquals(data, full.body, "ciclo " + i + ": arquivo inteiro mesmo abrindo no meio da pré-carga");
            assertNull(session.error(), "ciclo " + i);
            session.close();
        }
        long deadline = System.currentTimeMillis() + 3_000;
        while (System.currentTimeMillis() < deadline
                && (countFiles(tempDir.resolve("tmp").resolve("prefetch")) > 0
                || countFiles(tempDir.resolve("tmp").resolve("relay")) > 0)) {
            Thread.sleep(50);
        }
        assertEquals(0, countFiles(tempDir.resolve("tmp").resolve("prefetch")),
                "a pré-carga não pode deixar arquivo para trás");
        assertEquals(0, countFiles(tempDir.resolve("tmp").resolve("relay")),
                "o relay não pode deixar arquivo para trás");
    }

    // ------------------------------------------------------------------ servidor falso com defeitos sorteados

    // ------------------------------------------- 5. regressões (defeitos achados no teste massivo)

    /**
     * Defeito 1: o vídeo já estava tocando, o VLC pediu de volta o início
     * (seek para 0, que descarta o buffer) e o link tinha expirado (403). O
     * relay concluía que "o vídeo ainda não começou" e desistia, em vez de
     * re-resolver os endereços e continuar do zero. A regra é: se o vídeo já
     * tocou alguma vez, uma recusa do link é sempre recuperável.
     */
    @Test
    void linkExpiradoDepoisDeUmSeekParaOInicioEReResolvido() throws Exception {
        byte[] data = bytes(2_000_000, 96);
        Flaky primary = flaky(data);
        Flaky novo = flaky(data);
        AtomicInteger recoveries = new AtomicInteger();
        TrackRecovery rec = () -> {
            recoveries.incrementAndGet();
            return new ResolvedStream(novo.url(), null, null, "estresse", data.length, null,
                    List.of(), List.of());
        };
        // Só um endereço: sem alternativo, a única saída para o 403 é a re-resolução.
        RelaySession session = relay.open(stream(primary, null, null, data.length, null), rec);
        try {
            assertTrue(session.awaitReady(3_000), "erro: " + session.error());
            // 1) O vídeo começa a tocar (primeiros bytes entregues ao VLC).
            Response ini = get(session.videoUrl(), "bytes=0-50000", 8_000);
            assertEquals(206, ini.status);
            assertArrayEquals(Arrays.copyOfRange(data, 0, 50_001), ini.body);

            // 2) O link expira (toda requisição nova leva 403) e o servidor
            //    segura a resposta até o teste abrir o portão.
            primary.expireAfterBytes = 0;
            primary.gate = new java.util.concurrent.CountDownLatch(1);

            // 3) Um seek para longe (1,5 MB): o relay abre conexão nova e fica
            //    esperando a resposta no portão.
            Thread longe = new Thread(() -> {
                try {
                    get(session.videoUrl(), "bytes=1500000-1510000", 8_000);
                } catch (IOException ignored) {
                }
            });
            longe.start();
            Thread.sleep(250);

            // 4) O VLC pede o início de novo: o buffer é descartado (base=0,
            //    watermark=0) e a conexão nova também espera no portão.
            Thread inicio = new Thread(() -> {
                try {
                    inicioResp.set(get(session.videoUrl(), "bytes=0-20000", 20_000));
                } catch (IOException e) {
                    inicioErro.set(e);
                }
            });
            inicio.start();
            Thread.sleep(250);
            primary.gate.countDown(); // agora as duas conexões recebem 403
            inicio.join(20_000);
            longe.join(8_000);

            assertNull(inicioErro.get(), "leitura do início falhou: " + inicioErro.get());
            Response r = inicioResp.get();
            assertNotNull(r, "a leitura do início não respondeu");
            assertEquals(206, r.status, "o seek para o início depois do link expirar deve ser re-resolvido");
            assertArrayEquals(Arrays.copyOfRange(data, 0, 20_001), r.body);
            assertNull(session.error(), "erro da sessão: " + session.error());
            assertTrue(recoveries.get() >= 1, "a faixa deveria ter pedido endereços novos");

            Response full = get(session.videoUrl(), "bytes=0-", 20_000);
            assertEquals(206, full.status);
            assertArrayEquals(data, full.body, "arquivo inteiro depois da recuperação");
        } finally {
            primary.gate.countDown();
            session.close();
        }
    }

    private final java.util.concurrent.atomic.AtomicReference<Response> inicioResp =
            new java.util.concurrent.atomic.AtomicReference<>();
    private final java.util.concurrent.atomic.AtomicReference<IOException> inicioErro =
            new java.util.concurrent.atomic.AtomicReference<>();

    /**
     * Defeito 2: no início em paralelo (hedge), o endereço alternativo
     * respondeu 403 antes de o principal (lento, mas bom) responder 206 — e a
     * resposta de erro "venceu", derrubando a reprodução. Só uma resposta boa
     * pode ganhar a corrida; um erro só vale se as duas conexões falharem.
     */
    @Test
    void respostaDeErroDoAlternativoNaoVenceOConexaoPrincipalBoa() throws Exception {
        byte[] data = bytes(250_000, 97);
        Flaky primary = flaky(data);
        primary.headerDelayMs = 320; // mais lento que o hedge (150 ms), mas bom
        Flaky alternate = flaky(data);
        alternate.expireAfterBytes = 0; // responde 403 na hora
        RelaySession session = relay.open(stream(primary, List.of(alternate), null, data.length, null));
        try {
            assertTrue(session.awaitReady(5_000), "o principal bom deveria vencer: erro: " + session.error());
            Response full = get(session.videoUrl(), "bytes=0-", 15_000);
            assertEquals(206, full.status);
            assertArrayEquals(data, full.body);
            assertNull(session.error());
        } finally {
            session.close();
        }
    }

    /**
     * Defeito 3: depois de um erro fatal o worker da faixa termina; um pedido
     * Range seguinte limpava o erro e ficava esperando SERVE_WAIT_MS (15 s) por
     * bytes que nunca viriam. Tem de responder 503 na hora.
     */
    @Test
    void depoisDeErroFatalUmNovoRangeResponde503NaHora() throws Exception {
        byte[] data = bytes(300_000, 98);
        Flaky primary = flaky(data);
        primary.failFirstRequests = 1_000_000;
        primary.failStatus = 403;
        RelaySession session = relay.open(stream(primary, null, null, data.length, null));
        try {
            assertTrue(!session.awaitReady(3_000), "deveria falhar (403 sem alternativo)");
            assertNotNull(session.error());
            long t0 = System.currentTimeMillis();
            Response r = get(session.videoUrl(), "bytes=150000-", 5_000);
            long elapsed = System.currentTimeMillis() - t0;
            assertEquals(503, r.status);
            assertTrue(elapsed < 2_000, "respondeu em " + elapsed + " ms (não pode esperar os 15 s do SERVE_WAIT_MS)");
        } finally {
            session.close();
        }
    }

    /**
     * Servidor de vídeo falso com defeitos programáveis: atraso antes dos
     * cabeçalhos, recusa (403/503) nas primeiras N requisições, "link expira"
     * depois de X bytes servidos, corte da conexão a cada N bytes, lentidão por
     * bloco. O corpo servido é sempre o arquivo original.
     */
    private static final class Flaky implements AutoCloseable {
        private final HttpServer server;
        final byte[] data;
        volatile long headerDelayMs = 0;
        /** As primeiras N requisições respondem {@link #failStatus}; depois, 206. */
        volatile int failFirstRequests = 0;
        volatile int failStatus = 403;
        /** A partir de X bytes servidos (total), passa a responder 403 (link expirado). */
        volatile long expireAfterBytes = -1;
        /** Corta a conexão a cada N bytes entregues (sem recusar a retomada). */
        volatile long dropEveryBytes = -1;
        /** O primeiro corte só acontece depois de X bytes. */
        volatile long dropFirstAt = 0;
        volatile long chunkDelayMs = 0;
        /** Se não nulo, a requisição só é respondida depois que o teste abrir o portão. */
        volatile java.util.concurrent.CountDownLatch gate;
        final AtomicInteger requests = new AtomicInteger();
        final AtomicLong served = new AtomicLong();
        private final AtomicBoolean cutDone = new AtomicBoolean();

        Flaky(byte[] data) throws IOException {
            this.data = data;
            server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            server.createContext("/v", this::handle);
            server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
            server.start();
        }

        String url() {
            return "http://127.0.0.1:" + server.getAddress().getPort() + "/v";
        }

        private void handle(HttpExchange ex) throws IOException {
            try {
                int n = requests.incrementAndGet();
                java.util.concurrent.CountDownLatch g = gate;
                if (g != null) {
                    try {
                        g.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        ex.close();
                        return;
                    }
                }
                if (headerDelayMs > 0) {
                    try {
                        Thread.sleep(headerDelayMs);
                    } catch (InterruptedException e) {
                        ex.close();
                        return;
                    }
                }
                if (n <= failFirstRequests) {
                    ex.sendResponseHeaders(failStatus, -1);
                    ex.close();
                    return;
                }
                String range = ex.getRequestHeaders().getFirst("Range");
                long start = 0;
                if (range != null && range.startsWith("bytes=")) {
                    String spec = range.substring(6);
                    int dash = spec.indexOf('-');
                    if (dash > 0) {
                        start = Long.parseLong(spec.substring(0, dash));
                    }
                }
                if (expireAfterBytes >= 0 && served.get() >= expireAfterBytes) {
                    ex.sendResponseHeaders(403, -1);
                    ex.close();
                    return;
                }
                if (start >= data.length) {
                    ex.getResponseHeaders().set("Content-Range", "bytes */" + data.length);
                    ex.sendResponseHeaders(416, -1);
                    ex.close();
                    return;
                }
                long len = data.length - start;
                ex.getResponseHeaders().set("Accept-Ranges", "bytes");
                ex.getResponseHeaders().set("Content-Range",
                        "bytes " + start + "-" + (data.length - 1) + "/" + data.length);
                ex.sendResponseHeaders(206, len);
                OutputStream out = ex.getResponseBody();
                long pos = 0;
                // Cada conexao entrega no maximo cutAt bytes e e cortada; o
                // primeiro corte e em dropFirstAt, os seguintes a cada dropEveryBytes.
                long cutAt = -1;
                if (dropEveryBytes > 0) {
                    cutAt = cutDone.compareAndSet(false, true) ? Math.max(dropFirstAt, 1) : dropEveryBytes;
                }
                int chunk = 16 * 1024;
                while (pos < len) {
                    if (cutAt > 0 && pos >= cutAt) {
                        break; // corta a conexão no meio
                    }
                    int size = (int) Math.min(chunk, len - pos);
                    if (cutAt > 0) {
                        size = (int) Math.min(size, cutAt - pos);
                    }
                    out.write(data, (int) (start + pos), size);
                    out.flush();
                    pos += size;
                    served.addAndGet(size);
                    if (chunkDelayMs > 0) {
                        try {
                            Thread.sleep(chunkDelayMs);
                        } catch (InterruptedException e) {
                            break;
                        }
                    }
                    if (expireAfterBytes >= 0 && served.get() >= expireAfterBytes) {
                        break; // o link expira no meio: corta a conexão
                    }
                }
                ex.close();
            } catch (IOException | RuntimeException ignored) {
                try {
                    ex.close();
                } catch (RuntimeException ignored2) {
                }
            }
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
