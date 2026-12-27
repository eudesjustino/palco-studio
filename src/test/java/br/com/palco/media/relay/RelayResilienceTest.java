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
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Fases 1 e 2 da robustez da reprodução online, exercitadas com servidores de
 * vídeo falsos (HTTP local):
 * <ul>
 *   <li>início em paralelo (hedged): a segunda conexão vale quando a primeira trava;</li>
 *   <li>troca de endereço: 403 ou queda no meio vai para o endereço alternativo do
 *       mesmo formato antes de desistir;</li>
 *   <li>re-resolução no meio da reprodução: link expirado pede endereços novos e
 *       continua do ponto exato onde parou;</li>
 *   <li>pré-carga do próximo item: os primeiros bytes em disco viram o começo do
 *       buffer e o relay continua de onde a pré-carga parou;</li>
 *   <li>medição da velocidade real e do buffer à frente (qualidade adaptativa).</li>
 * </ul>
 */
class RelayResilienceTest {

    @TempDir
    Path tempDir;

    private final List<Upstream> upstreams = new ArrayList<>();
    private MediaRelay relay;

    @BeforeEach
    void setUp() throws Exception {
        RelayTrack.lookaheadBytes = 256 * 1024;
        RelayTrack.hedgeDelayMs = 200;
        relay = new MediaRelay(tempDir.resolve("tmp"));
    }

    @AfterEach
    void tearDown() {
        RelayTrack.lookaheadBytes = RelayTrack.LOOKAHEAD_BYTES;
        RelayTrack.hedgeDelayMs = 400;
        if (relay != null) {
            relay.close();
        }
        for (Upstream u : upstreams) {
            u.close();
        }
    }

    private static byte[] bytes(int size, long seed) {
        byte[] data = new byte[size];
        new Random(seed).nextBytes(data);
        return data;
    }

    private Upstream upstream(byte[] data) throws IOException {
        Upstream u = new Upstream(data);
        upstreams.add(u);
        return u;
    }

    private static ResolvedStream remoteWith(String mediaUrl, List<String> mediaAlt, String audioUrl,
                                             List<String> audioAlt, long total, String key) {
        return new ResolvedStream(mediaUrl, audioUrl, null, "teste", total, key,
                mediaAlt == null ? List.of() : mediaAlt, audioAlt == null ? List.of() : audioAlt);
    }

    // ------------------------------------------------------------------ item 1

    @Test
    void inicioEmParaleloUsaASegundaConexaoQuandoAPrimeiraTrava() throws Exception {
        byte[] data = bytes(300_000, 1);
        Upstream travado = upstream(data);
        travado.headerDelayMs = 4_000; // nunca responde a tempo
        Upstream rapido = upstream(data);
        ResolvedStream stream = remoteWith(travado.url(), List.of(rapido.url()), null, null, data.length, null);

        long t0 = System.currentTimeMillis();
        RelaySession session = relay.open(stream);
        assertTrue(session.awaitReady(1_500), "a segunda conexão deve entregar os primeiros bytes");
        long elapsed = System.currentTimeMillis() - t0;
        assertTrue(elapsed < 1_500, "não pode esperar a conexão travada (" + elapsed + " ms)");

        Response r = get(session.videoUrl(), "bytes=0-");
        assertEquals(206, r.status);
        assertArrayEquals(data, r.body, "o arquivo inteiro deve vir da conexão que respondeu");
        assertTrue(rapido.requests.get() >= 1, "a segunda conexão foi aberta no endereço alternativo");
        assertTrue(rapido.ranges.contains("bytes=0-"), rapido.ranges.toString());
        assertNull(session.error());
        session.close();
    }

    @Test
    void naoAbreSegundaConexaoQuandoAPrincipalResponde() throws Exception {
        byte[] data = bytes(200_000, 2);
        Upstream principal = upstream(data);
        Upstream alternativo = upstream(data);
        ResolvedStream stream = remoteWith(principal.url(), List.of(alternativo.url()), null, null, data.length, null);
        RelaySession session = relay.open(stream);
        assertTrue(session.awaitReady(3_000));
        assertEquals(0, alternativo.requests.get(), "sem atraso, só a conexão principal é usada");
        assertEquals(1, principal.requests.get());
        session.close();
    }

    // ------------------------------------------------- cabeçalhos do cliente (rodada 15)

    @Test
    void relayRepeteOsCabecalhosDoClienteQueGerouOLink() throws Exception {
        byte[] data = bytes(120_000, 77);
        Upstream u = upstream(data);
        ResolvedStream stream = remoteWith(u.url(), null, null, null, data.length, null)
                .withHeaders(java.util.Map.of("User-Agent", "TV-Samsung/1.0 (cliente do yt-dlp)",
                        "X-Youtube-Client-Name", "85"), java.util.Map.of());
        RelaySession session = relay.open(stream);
        assertTrue(session.awaitReady(3_000));
        assertEquals("TV-Samsung/1.0 (cliente do yt-dlp)", u.userAgents.get(0),
                "o relay deve usar o User-Agent do cliente que o yt-dlp usou, não um Chrome fixo");
        assertEquals("85", u.clientNames.get(0), "os demais cabeçalhos do http_headers também vão junto");
        session.close();
    }

    @Test
    void semCabecalhosORelayMantemONavegadorPadrao() throws Exception {
        byte[] data = bytes(120_000, 78);
        Upstream u = upstream(data);
        ResolvedStream stream = remoteWith(u.url(), null, null, null, data.length, null);
        RelaySession session = relay.open(stream);
        assertTrue(session.awaitReady(3_000));
        assertEquals(MediaRelay.BROWSER_USER_AGENT, u.userAgents.get(0));
        session.close();
    }

    @Test
    void inicioEmParaleloRepeteAMesmaUrlQuandoNaoHaAlternativa() throws Exception {
        byte[] data = bytes(200_000, 3);
        Upstream unico = upstream(data);
        unico.headerDelayMs = 1_200; // trava mais que hedgeDelayMs
        ResolvedStream stream = remoteWith(unico.url(), null, null, null, data.length, null);
        RelaySession session = relay.open(stream);
        assertTrue(session.awaitReady(3_000), "a segunda conexão (mesmo endereço) deve destravar o início");
        assertTrue(unico.requests.get() >= 2, "duas conexões em paralelo: " + unico.requests.get());
        assertArrayEquals(data, get(session.videoUrl(), "bytes=0-").body);
        session.close();
    }

    @Test
    void comOValorPadraoDeFabricaOInicioFicaAbaixoDeUmSegundo() throws Exception {
        // Regra do Palco: do pedido ao vídeo tocando, no máximo 1 s. Mesmo com a
        // conexão principal travada, a segunda (aberta após o hedge padrão) tem
        // de trazer os primeiros bytes dentro desse prazo.
        RelayTrack.hedgeDelayMs = RelayTrack.DEFAULT_HEDGE_DELAY_MS;
        assertTrue(RelayTrack.DEFAULT_HEDGE_DELAY_MS <= 500,
                "o hedge padrão precisa caber na regra de 1 s: " + RelayTrack.DEFAULT_HEDGE_DELAY_MS);
        byte[] data = bytes(300_000, 21);
        Upstream travado = upstream(data);
        travado.headerDelayMs = 5_000;
        Upstream rapido = upstream(data);
        ResolvedStream stream = remoteWith(travado.url(), List.of(rapido.url()), null, null, data.length, null);

        long t0 = System.currentTimeMillis();
        RelaySession session = relay.open(stream);
        assertTrue(session.awaitReady(2_000), "a segunda conexão deve entregar os primeiros bytes");
        long elapsed = System.currentTimeMillis() - t0;
        assertTrue(elapsed < 1_000, "primeiros bytes em " + elapsed + " ms (limite 1000 ms)");
        session.close();
    }

    // ------------------------------------------------------------------ item 2

    @Test
    void trocaDeEnderecoQuandoOPrincipalRecusa403() throws Exception {
        byte[] data = bytes(250_000, 4);
        Upstream principal = upstream(data);
        principal.status = 403;
        Upstream alternativo = upstream(data);
        ResolvedStream stream = remoteWith(principal.url(), List.of(alternativo.url()), null, null, data.length, null);

        RelaySession session = relay.open(stream);
        assertTrue(session.awaitReady(3_000), "o endereço alternativo deve entrar no lugar do recusado");
        assertEquals(1, principal.requests.get());
        assertTrue(alternativo.requests.get() >= 1);
        assertArrayEquals(data, get(session.videoUrl(), "bytes=0-").body);
        assertNull(session.error());
        session.close();
    }

    @Test
    void trocaDeEnderecoQuandoOPrincipalCaiNoMeio() throws Exception {
        byte[] data = bytes(400_000, 5);
        Upstream principal = upstream(data);
        principal.dropFirstAfter = 100_000;   // entrega 100 KB e corta
        principal.refuseAfterBytes = 100_000; // e a retomada já é recusada (link expirado)
        Upstream alternativo = upstream(data);
        ResolvedStream stream = remoteWith(principal.url(), List.of(alternativo.url()), null, null, data.length, null);

        RelaySession session = relay.open(stream);
        assertTrue(session.awaitReady(3_000));
        Response r = get(session.videoUrl(), "bytes=0-");
        assertEquals(206, r.status);
        assertArrayEquals(data, r.body, "o VLC recebe o arquivo inteiro sem perceber a troca");
        assertTrue(alternativo.ranges.stream().anyMatch(x -> startOf(x) >= 90_000),
                "o alternativo continua do ponto onde o principal parou: " + alternativo.ranges);
        assertNull(session.error());
        session.close();
    }

    @Test
    void faixaDeAudioTambemTrocaDeEndereco() throws Exception {
        byte[] video = bytes(150_000, 6);
        byte[] audio = bytes(120_000, 7);
        Upstream v = upstream(video);
        Upstream a1 = upstream(audio);
        a1.status = 403;
        Upstream a2 = upstream(audio);
        ResolvedStream stream = remoteWith(v.url(), null, a1.url(), List.of(a2.url()), video.length, null);

        RelaySession session = relay.open(stream);
        assertTrue(session.awaitReady(3_000), "o áudio deve vir do endereço alternativo");
        assertTrue(session.hasAudio());
        assertArrayEquals(audio, get(session.audioUrl(), "bytes=0-").body);
        assertNull(session.error());
        session.close();
    }

    // ------------------------------------------- sonda do VLC no fim do arquivo

    @Test
    void sondaDoFimDoArquivoResponde416ESemMatarODownload() throws Exception {
        byte[] data = bytes(300_000, 12);
        Upstream up = upstream(data);
        ResolvedStream stream = remoteWith(up.url(), null, null, null, data.length, null);
        RelaySession session = relay.open(stream);
        assertTrue(session.awaitReady(3_000));

        // O VLC sonda o fim do arquivo (índice do MP4) antes de tocar.
        Response tail = get(session.videoUrl(), "bytes=" + data.length + "-");
        assertEquals(416, tail.status, "pedido além do fim deve responder 416");

        // Em seguida lê do começo: o worker continua baixando (não morreu na sonda).
        Response r = get(session.videoUrl(), "bytes=0-");
        assertEquals(206, r.status);
        assertArrayEquals(data, r.body, "o worker continua baixando depois da sonda");
        assertNull(session.error());
        session.close();
    }

    @Test
    void sondaDoFimNoMeioDaReproducaoNaoInterrompeOSeekSeguinte() throws Exception {
        byte[] data = bytes(600_000, 13);
        RelayTrack.lookaheadBytes = 200_000; // buffer pequeno: o download espera o VLC
        Upstream up = upstream(data);
        ResolvedStream stream = remoteWith(up.url(), null, null, null, data.length, null);
        RelaySession session = relay.open(stream);
        assertTrue(session.awaitReady(3_000));

        Response head = get(session.videoUrl(), "bytes=0-99999");
        assertEquals(206, head.status);
        Response tail = get(session.videoUrl(), "bytes=" + data.length + "-");
        assertEquals(416, tail.status);

        // Seek para frente depois da sonda: o worker acorda e baixa do novo ponto.
        Response part = get(session.videoUrl(), "bytes=450000-");
        assertEquals(206, part.status);
        assertArrayEquals(Arrays.copyOfRange(data, 450_000, data.length), part.body);
        assertNull(session.error());
        session.close();
    }

    // ------------------------------------------------------------------ item 3

    @Test
    void reResolveNoMeioDaReproducaoContinuaDoPonto() throws Exception {
        byte[] data = bytes(400_000, 8);
        Upstream antigo = upstream(data);
        antigo.dropFirstAfter = 120_000;
        antigo.refuseAfterBytes = 120_000;
        Upstream novo = upstream(data);
        AtomicInteger refreshes = new AtomicInteger();
        TrackRecovery recovery = () -> {
            refreshes.incrementAndGet();
            return new ResolvedStream(novo.url(), null, null, "teste", data.length);
        };

        RelaySession session = relay.open(remoteWith(antigo.url(), null, null, null, data.length, null), recovery);
        assertTrue(session.awaitReady(3_000));
        Response r = get(session.videoUrl(), "bytes=0-");
        assertEquals(206, r.status);
        assertArrayEquals(data, r.body, "o vídeo continua do ponto onde parou, com endereços novos");
        assertEquals(1, refreshes.get(), "uma re-resolução resolve");
        assertTrue(novo.ranges.stream().anyMatch(x -> startOf(x) >= 110_000), "continua do ponto: " + novo.ranges);
        assertNull(session.error());
        session.close();
    }

    @Test
    void reResolucaoQueFalhaMarcaErroSemFicarPreso() throws Exception {
        byte[] data = bytes(300_000, 9);
        Upstream antigo = upstream(data);
        antigo.dropFirstAfter = 150_000;
        antigo.refuseAfterBytes = 150_000;
        TrackRecovery recovery = () -> {
            throw new IllegalStateException("sem rede");
        };
        RelaySession session = relay.open(remoteWith(antigo.url(), null, null, null, data.length, null), recovery);
        assertTrue(session.awaitReady(3_000));
        Response r = get(session.videoUrl(), "bytes=0-");
        assertEquals(150_000, r.body.length, "entrega o que já tinha baixado antes de desistir");
        long deadline = System.currentTimeMillis() + 3_000;
        while (session.error() == null && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }
        assertNotNull(session.error(), "sem endereços novos e sem alternativos, a faixa precisa avisar a falha");
        assertTrue(session.error().contains("403"), session.error());
        session.close();
    }

    @Test
    void sessaoAdotadaPassaAUsarORecoveryDeQuemAdotou() throws Exception {
        // 4 MB: com o limite de leitura adiantada (256 KB) o upstream fica
        // bloqueado no meio do envio, então o 403 armado abaixo pega a conexão
        // ainda viva (com 400 KB o arquivo inteiro já teria ido para o socket).
        byte[] data = bytes(4_000_000, 11);
        Upstream antigo = upstream(data);
        Upstream novo = upstream(data);
        AtomicInteger antigos = new AtomicInteger();
        AtomicInteger novos = new AtomicInteger();
        TrackRecovery recoveryAntigo = () -> {
            antigos.incrementAndGet();
            return null;
        };
        TrackRecovery recoveryNovo = () -> {
            novos.incrementAndGet();
            return new ResolvedStream(novo.url(), null, null, "teste", data.length);
        };

        RelaySession session = relay.open(remoteWith(antigo.url(), null, null, null, data.length, null), recoveryAntigo);
        assertTrue(session.awaitReady(3_000));
        // O show assume a sessão que a prévia abriu: mesma sessão, mesmo buffer, outro dono.
        session.adoptRecovery(recoveryNovo);
        antigo.refuseAfterBytes = 50_000; // o link "expira" no meio da reprodução

        Response r = get(session.videoUrl(), "bytes=0-");
        assertEquals(206, r.status);
        assertArrayEquals(data, r.body, "a sessão adotada continua do ponto onde parou, com endereços novos");
        assertEquals(0, antigos.get(), "o dono antigo do relay não é mais consultado");
        assertEquals(1, novos.get(), "quem adotou passa a pedir os endereços novos");
        assertNull(session.error());
        session.close();
    }

    // ------------------------------------------------------------------ item 6

    @Test
    void preCargaDoProximoItemAbreQuaseNaHora() throws Exception {
        byte[] data = bytes(500_000, 10);
        Upstream up = upstream(data);
        ResolvedStream stream = remoteWith(up.url(), null, null, null, data.length, "abc@1080");
        relay.prefetch().start(stream.cacheKey(), stream, 200_000);
        waitForPrefetch(5_000);

        long t0 = System.currentTimeMillis();
        RelaySession session = relay.open(stream);
        assertTrue(session.awaitReady(300), "com a pré-carga, o vídeo abre quase na hora");
        long elapsed = System.currentTimeMillis() - t0;
        assertTrue(elapsed < 400, "abertura imediata (" + elapsed + " ms)");
        assertTrue(session.downloadedBytes() >= 200_000, "o buffer já começa com a pré-carga");
        Response r = get(session.videoUrl(), "bytes=0-");
        assertEquals(206, r.status);
        assertArrayEquals(data, r.body);
        assertTrue(up.ranges.contains("bytes=200000-"),
                "o relay continua de onde a pré-carga parou: " + up.ranges);
        assertNull(session.error());
        session.close();
    }

    @Test
    void comPreCargaAConectacaoTravadaNaoSeguraOBuffer() throws Exception {
        // Pré-carga pronta + servidor principal que não responde: o relay tem de
        // abrir a segunda conexão (alternativa) para continuar enchendo o buffer,
        // em vez de esperar os 4 s do principal só porque o cache já tem bytes.
        RelayTrack.lookaheadBytes = 1_000_000;
        byte[] data = bytes(500_000, 31);
        Upstream lento = upstream(data);
        lento.headerDelayMs = 4_000;
        Upstream rapido = upstream(data);
        Upstream origem = upstream(data);
        ResolvedStream prefetchStream = remoteWith(origem.url(), null, null, null, data.length, "pre@1080");
        relay.prefetch().start(prefetchStream.cacheKey(), prefetchStream, 200_000);
        waitForPrefetch(5_000);

        ResolvedStream stream = remoteWith(lento.url(), List.of(rapido.url()), null, null, data.length, "pre@1080");
        long t0 = System.currentTimeMillis();
        RelaySession session = relay.open(stream);
        assertTrue(session.awaitReady(300), "a pré-carga já dá para tocar");
        long deadline = System.currentTimeMillis() + 1_500;
        while (session.downloadedBytes() < data.length && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }
        long elapsed = System.currentTimeMillis() - t0;
        assertEquals(data.length, session.downloadedBytes(), "o buffer tem de continuar crescendo");
        assertTrue(elapsed < 1_500, "a segunda conexão enche o buffer sem esperar o principal (" + elapsed + " ms)");
        assertTrue(rapido.ranges.stream().anyMatch(x -> startOf(x) >= 190_000),
                "o alternativo continua de onde a pré-carga parou: " + rapido.ranges);
        assertArrayEquals(data, get(session.videoUrl(), "bytes=0-").body);
        session.close();
    }

    @Test
    void preCargaDescartadaSeOTamanhoDoVideoMudar() throws Exception {
        byte[] data = bytes(400_000, 11);
        Upstream up = upstream(data);
        ResolvedStream antigo = remoteWith(up.url(), null, null, null, 300_000, "xyz@1080");
        relay.prefetch().start(antigo.cacheKey(), antigo, 100_000);
        waitForPrefetch(5_000);

        ResolvedStream atual = remoteWith(up.url(), null, null, null, data.length, "xyz@1080");
        RelaySession session = relay.open(atual);
        assertTrue(session.awaitReady(3_000));
        assertTrue(up.ranges.contains("bytes=0-"), "sem confiança na pré-carga, baixa desde o começo: " + up.ranges);
        assertArrayEquals(data, get(session.videoUrl(), "bytes=0-").body);
        session.close();
    }

    // ------------------------------------------------------------------ item 5

    @Test
    void medeVelocidadeRealEBufferAFrente() throws Exception {
        RelayTrack.lookaheadBytes = 1_000_000; // cabe o arquivo inteiro no cache
        byte[] data = bytes(300_000, 12);
        Upstream up = upstream(data);
        RelaySession session = relay.open(ResolvedStream.remote(up.url(), null, "teste", data.length));
        assertTrue(session.awaitReady(3_000));
        long deadline = System.currentTimeMillis() + 3_000;
        while (session.downloadedBytes() < data.length && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        assertEquals(data.length, session.downloadedBytes());
        // A velocidade fecha a janela no fim do arquivo; num runner rápido o último bloco
        // pode ser escrito um instante antes do EOF ser lido.
        long speedDeadline = System.currentTimeMillis() + 2_000;
        while (session.videoSpeedBps() <= 0 && System.currentTimeMillis() < speedDeadline) {
            Thread.sleep(20);
        }
        assertTrue(session.videoSpeedBps() > 0, "a velocidade real do download é medida");
        assertEquals(data.length, session.videoAheadBytes(), "com o VLC ainda sem ler, todo o baixado está à frente");

        Response head = get(session.videoUrl(), "bytes=0-65535");
        assertEquals(65_536, head.body.length);
        assertEquals(data.length - 65_536, session.videoAheadBytes(), "buffer à frente = baixado menos o que o VLC leu");
        session.close();
    }

    // ------------------------------------------------------------------ apoio

    /** Espera a pré-carga terminar (o arquivo pronto tem extensão .bin). */
    private void waitForPrefetch(long timeoutMs) throws InterruptedException, IOException {
        Path dir = tempDir.resolve("tmp").resolve("prefetch");
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            try (var list = Files.list(dir)) {
                if (list.anyMatch(p -> p.getFileName().toString().endsWith(".bin"))) {
                    return;
                }
            }
            Thread.sleep(25);
        }
        throw new AssertionError("a pré-carga não terminou a tempo em " + dir);
    }

    /** Offset inicial de um cabeçalho {@code bytes=N-} (ou -1). */
    private static long startOf(String range) {
        if (range == null || !range.startsWith("bytes=")) {
            return -1;
        }
        String spec = range.substring(6);
        int dash = spec.indexOf('-');
        try {
            return Long.parseLong(spec.substring(0, dash).trim());
        } catch (RuntimeException e) {
            return -1;
        }
    }

    private record Response(int status, byte[] body) {
    }

    private static Response get(String url, String range) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) URI.create(url).toURL().openConnection();
        conn.setConnectTimeout(3_000);
        conn.setReadTimeout(20_000);
        conn.setRequestProperty("Range", range);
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

    /**
     * Servidor de vídeo falso com defeitos programáveis: atraso antes de
     * responder, corte no meio, recusa (403) depois de certa quantidade de
     * bytes e contagem de requisições/Ranges recebidos.
     */
    private static final class Upstream implements AutoCloseable {
        private final HttpServer server;
        final byte[] data;
        volatile int status = 206;
        /** A partir deste total de bytes servidos, passa a responder 403 (link expirado). */
        volatile long refuseAfterBytes = -1;
        /** Na primeira conexão, entrega só até este ponto e fecha (queda no meio). */
        volatile long dropFirstAfter = -1;
        /** Atraso antes de mandar os cabeçalhos (conexão que não responde). */
        volatile long headerDelayMs = 0;
        final AtomicInteger requests = new AtomicInteger();
        final AtomicLong served = new AtomicLong();
        final List<String> ranges = Collections.synchronizedList(new ArrayList<>());
        /** Cabeçalhos recebidos em cada pedido (User-Agent e X-Youtube-Client-Name do link). */
        final List<String> userAgents = Collections.synchronizedList(new ArrayList<>());
        final List<String> clientNames = Collections.synchronizedList(new ArrayList<>());

        Upstream(byte[] data) throws IOException {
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
                String range = ex.getRequestHeaders().getFirst("Range");
                if (range != null) {
                    ranges.add(range);
                }
                String ua = ex.getRequestHeaders().getFirst("User-Agent");
                userAgents.add(ua == null ? "" : ua);
                String clientName = ex.getRequestHeaders().getFirst("X-Youtube-Client-Name");
                clientNames.add(clientName == null ? "" : clientName);
                if (headerDelayMs > 0) {
                    try {
                        Thread.sleep(headerDelayMs);
                    } catch (InterruptedException e) {
                        ex.close();
                        return;
                    }
                }
                long start = 0;
                if (range != null && range.startsWith("bytes=")) {
                    String spec = range.substring(6);
                    int dash = spec.indexOf('-');
                    if (dash > 0) {
                        start = Long.parseLong(spec.substring(0, dash));
                    }
                }
                int code = status;
                if (code == 206 && refuseAfterBytes >= 0 && served.get() >= refuseAfterBytes) {
                    code = 403;
                }
                if (code != 206) {
                    ex.sendResponseHeaders(code, -1);
                    ex.close();
                    return;
                }
                if (start >= data.length) {
                    ex.sendResponseHeaders(416, -1);
                    ex.close();
                    return;
                }
                long len = data.length - start;
                ex.getResponseHeaders().set("Accept-Ranges", "bytes");
                ex.getResponseHeaders().set("Content-Range", "bytes " + start + "-" + (data.length - 1) + "/" + data.length);
                ex.sendResponseHeaders(206, len);
                OutputStream out = ex.getResponseBody();
                long limit = len;
                if (dropFirstAfter >= 0 && n == 1) {
                    limit = Math.min(limit, dropFirstAfter);
                }
                long pos = 0;
                int chunk = 16 * 1024;
                while (pos < limit) {
                    int size = (int) Math.min(chunk, limit - pos);
                    out.write(data, (int) (start + pos), size);
                    out.flush();
                    pos += size;
                    served.addAndGet(size);
                    if (refuseAfterBytes >= 0 && served.get() >= refuseAfterBytes) {
                        break; // o "link expira" no meio: corta a conexão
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
