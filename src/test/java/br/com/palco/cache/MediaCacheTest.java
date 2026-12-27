package br.com.palco.cache;

import br.com.palco.media.ResolvedStream;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Cache local como fonte da verdade (Fase C): manifesto em disco, pré-carga
 * por tempo (ou inteira), empréstimo para o relay, pinos que não saem por
 * espaço e limite LRU. Usa um servidor de vídeo falso com Range.
 */
class MediaCacheTest {

    @TempDir
    Path tempDir;

    private final List<MediaCache> caches = new ArrayList<>();
    private final List<Upstream> upstreams = new ArrayList<>();

    @AfterEach
    void tearDown() {
        for (MediaCache c : caches) {
            try {
                c.close();
            } catch (RuntimeException ignored) {
            }
        }
        for (Upstream u : upstreams) {
            u.close();
        }
    }

    private MediaCache cache(long maxBytes) {
        return cache(maxBytes, System::currentTimeMillis);
    }

    private MediaCache cache(long maxBytes, java.util.function.LongSupplier clock) {
        MediaCache c = new MediaCache(tempDir.resolve("cache"), maxBytes, clock);
        caches.add(c);
        return c;
    }

    private static byte[] bytes(int size, long seed) {
        byte[] data = new byte[size];
        new Random(seed).nextBytes(data);
        return data;
    }

    private Upstream upstream(byte[] video, byte[] audio) throws IOException {
        Upstream u = new Upstream(video, audio);
        upstreams.add(u);
        return u;
    }

    // ------------------------------------------------------------ bytes por tempo

    @Test
    void bytesPorTempoUsaProporcaoDaDuracaoComFolgaELimite() {
        long total = 1024L * 1024 * 1024; // 1 GB
        // 10 s de um vídeo de 1 h: 1 GB * 10/3600 * 1,25
        long esperado = (long) Math.ceil(total * 10.0 / 3600.0 * 1.25);
        assertEquals(esperado, MediaCache.bytesForSeconds(total, 3600, 10));
        // Vídeo curto: nunca mais do que o arquivo inteiro.
        assertEquals(500_000, MediaCache.bytesForSeconds(500_000, 60, 10));
        // Sem duração conhecida: estimativa por bitrate (1,5 MB/s).
        assertEquals(15_000_000, MediaCache.bytesForSeconds(0, 0, 10));
        // Piso de 2 MB para vídeos longos com taxa baixa.
        assertEquals(2L * MediaCache.MB, MediaCache.bytesForSeconds(total, 360_000, 10));
        assertEquals(MediaCache.MIN_AUDIO_PREFETCH_BYTES, MediaCache.audioBytesForSeconds(0, 0, 10));
        assertEquals(512_000, MediaCache.audioBytesForSeconds(512_000, 3600, 10));
    }

    @Test
    void chaveDaQualidadeEVideo() {
        assertEquals("dQw4w9WgXcQ", MediaCache.videoIdOf("dQw4w9WgXcQ@1080"));
        assertEquals("1080p", MediaCache.qualityOf("dQw4w9WgXcQ@1080"));
        assertEquals("720p compat", MediaCache.qualityOf("dQw4w9WgXcQ@720@compat"));
        assertEquals("abc_DEF_123@480", MediaCache.base("abc/DEF:123@480"));
    }

    // ------------------------------------------------------------ pré-carga

    @Test
    void preCargaCompletaGravaOManifestoESobreviveAoReiniciar() throws Exception {
        byte[] video = bytes(300_000, 1);
        Upstream up = upstream(video, null);
        ResolvedStream stream = ResolvedStream.remote(up.url("v"), null, "Culto de domingo", video.length);
        MediaCache c = cache(100 * MediaCache.MB);

        MediaCache.PrefetchResult r = c.prefetch("vidAAA00001@1080", "Culto de domingo", stream, 120, 10, true,
                MediaCache.PRIORITY_NORMAL, 10_000, () -> false);

        assertTrue(r.complete());
        assertEquals(video.length, r.videoBytes());
        assertTrue(Files.isRegularFile(c.dir().resolve("manifest.json")));
        assertTrue(Files.isRegularFile(c.dir().resolve("vidAAA00001@1080-v.bin")));

        // "Abrir o app de novo": o manifesto é lido e a entrada continua lá.
        MediaCache reopened = cache(100 * MediaCache.MB);
        CacheEntry e = reopened.entry("vidAAA00001@1080");
        assertNotNull(e);
        assertTrue(e.complete());
        assertEquals(video.length, e.videoBytes());
        assertEquals(video.length, e.totalVideoBytes());
        assertEquals("Culto de domingo", e.title());
        assertEquals("vidAAA00001", e.videoId());
        assertEquals("1080p", e.quality());
        assertEquals(1, reopened.stats().complete());
        assertEquals(1, reopened.stats().videos());
    }

    @Test
    void preCargaParcialPorTempoGuardaOsSegundosPedidosENaoMarcaCompleto() throws Exception {
        byte[] video = bytes(4 * 1024 * 1024, 2);
        Upstream up = upstream(video, null);
        ResolvedStream stream = ResolvedStream.remote(up.url("v"), null, "Longo", video.length);
        MediaCache c = cache(100 * MediaCache.MB);

        MediaCache.PrefetchResult r = c.prefetch("vidPAR00001@720", "Longo", stream, 400, 10, false,
                MediaCache.PRIORITY_NORMAL, 10_000, () -> false);

        // 4 MB / 400 s = 10 KB/s; 10 s com folga = 131 KB → piso de 2 MB.
        assertEquals(2L * MediaCache.MB, r.videoBytes());
        assertEquals(video.length, r.totalVideoBytes());
        assertFalse(r.complete(), "pré-carga por tempo não guarda o vídeo inteiro");
        CacheEntry e = c.entry("vidPAR00001@720");
        assertTrue(e.partial());
        assertTrue(e.progress() > 0.49 && e.progress() < 0.51);
        // A pré-carga não passa do que foi pedido: uma única requisição com Range curto.
        assertEquals(1, up.requests.get());
        assertTrue(up.ranges.get(0).startsWith("bytes=0-2097151"), up.ranges.toString());
    }

    @Test
    void preCargaComAudioDashSoFicaCompletaComAsDuasFaixas() throws Exception {
        byte[] video = bytes(200_000, 3);
        byte[] audio = bytes(80_000, 4);
        Upstream up = upstream(video, audio);
        ResolvedStream stream = ResolvedStream.remote(up.url("v"), up.url("a"), "Com áudio", video.length);
        MediaCache c = cache(100 * MediaCache.MB);

        MediaCache.PrefetchResult r = c.prefetch("vidDAS00001@1080", "Com áudio", stream, 200, 10, true,
                MediaCache.PRIORITY_NORMAL, 10_000, () -> false);

        assertTrue(r.complete());
        assertEquals(video.length, r.videoBytes());
        assertEquals(audio.length, r.audioBytes());
        CacheEntry e = c.entry("vidDAS00001@1080");
        assertTrue(e.hasAudio());
        assertEquals(audio.length, e.totalAudioBytes());
        assertTrue(Files.isRegularFile(c.dir().resolve("vidDAS00001@1080-a.bin")));
        // Vídeo longo com áudio: a pré-carga por tempo guarda o áudio todo e parte do
        // vídeo, e a entrada NÃO pode contar como completa.
        byte[] longo = bytes(4 * 1024 * 1024, 41);
        byte[] audioCurto = bytes(80_000, 42);
        Upstream up2 = upstream(longo, audioCurto);
        MediaCache other = cache(100 * MediaCache.MB);
        MediaCache.PrefetchResult parcial = other.prefetch("vidDAS00002@1080", "Parcial com áudio",
                ResolvedStream.remote(up2.url("v"), up2.url("a"), "Parcial", longo.length), 400, 10, false,
                MediaCache.PRIORITY_NORMAL, 10_000, () -> false);
        assertFalse(parcial.complete());
        assertEquals(2L * MediaCache.MB, parcial.videoBytes());
        assertEquals(audioCurto.length, parcial.audioBytes());
    }

    @Test
    void preCargaRetomaDoPontoQueParou() throws Exception {
        byte[] video = bytes(6 * 1024 * 1024, 5);
        Upstream up = upstream(video, null);
        ResolvedStream stream = ResolvedStream.remote(up.url("v"), null, "Retomada", video.length);
        MediaCache c = cache(100 * MediaCache.MB);

        MediaCache.PrefetchResult first = c.prefetch("vidRET00001@1080", "Retomada", stream, 600, 10, false,
                MediaCache.PRIORITY_NORMAL, 10_000, () -> false);
        assertEquals(2L * MediaCache.MB, first.videoBytes());

        MediaCache.PrefetchResult second = c.prefetch("vidRET00001@1080", "Retomada", stream, 600, 10, true,
                MediaCache.PRIORITY_NORMAL, 10_000, () -> false);
        assertTrue(second.complete());
        assertEquals(video.length, second.videoBytes());
        assertEquals(2, up.requests.get(), "a segunda pré-carga continua do que já tinha");
        assertTrue(up.ranges.get(1).startsWith("bytes=2097152-"), up.ranges.toString());
        assertEquals(video.length, Files.size(c.dir().resolve("vidRET00001@1080-v.bin")));
    }

    @Test
    void preCargaCanceladaGuardaOQueBaixouEPodeSerRetomada() throws Exception {
        byte[] video = bytes(6 * 1024 * 1024, 6);
        Upstream up = upstream(video, null);
        up.chunkDelayMs = 15;
        ResolvedStream stream = ResolvedStream.remote(up.url("v"), null, "Cancelada", video.length);
        MediaCache c = cache(100 * MediaCache.MB);

        AtomicBoolean cancelled = new AtomicBoolean();
        Thread t = Thread.ofVirtual().start(() -> {
            try {
                Thread.sleep(120);
            } catch (InterruptedException ignored) {
            }
            cancelled.set(true);
        });
        MediaCache.PrefetchResult r = c.prefetch("vidCAN00001@1080", "Cancelada", stream, 600, 10, true,
                MediaCache.PRIORITY_NORMAL, 30_000, cancelled::get);
        t.join();

        assertTrue(r.cancelled());
        assertFalse(r.complete());
        assertTrue(r.videoBytes() > 0, "o que baixou antes de cancelar fica no cache");
        assertTrue(r.videoBytes() < video.length);
        CacheEntry e = c.entry("vidCAN00001@1080");
        assertEquals(r.videoBytes(), e.videoBytes());
        assertFalse(e.complete());

        // Retomar depois conclui sem baixar de novo o começo.
        MediaCache.PrefetchResult full = c.prefetch("vidCAN00001@1080", "Cancelada", stream, 600, 10, true,
                MediaCache.PRIORITY_NORMAL, 30_000, () -> false);
        assertTrue(full.complete());
        assertEquals(video.length, full.videoBytes());
        assertTrue(up.ranges.get(1).startsWith("bytes=" + r.videoBytes() + "-"), up.ranges.toString());
    }

    @Test
    void preCargaNaoDisputaComChaveEmprestada() throws Exception {
        byte[] video = bytes(300_000, 7);
        Upstream up = upstream(video, null);
        ResolvedStream stream = ResolvedStream.remote(up.url("v"), null, "Em uso", video.length);
        MediaCache c = cache(100 * MediaCache.MB);
        c.prefetch("vidEMP00001@1080", "Em uso", stream, 60, 10, true, MediaCache.PRIORITY_NORMAL, 10_000, () -> false);
        int before = up.requests.get();

        MediaCache.Lease lease = c.lease("vidEMP00001@1080");
        MediaCache.PrefetchResult r = c.prefetch("vidEMP00001@1080", "Em uso", stream, 60, 10, true,
                MediaCache.PRIORITY_NORMAL, 10_000, () -> false);
        assertEquals(0, r.bytes(), "enquanto o relay usa a chave, a pré-carga não mexe nela");
        assertEquals(before, up.requests.get());
        lease.release();
    }

    // ------------------------------------------------------------ empréstimo

    @Test
    void emprestimoEntregaOsBytesEOManifestoRegistraOUso() throws Exception {
        byte[] video = bytes(300_000, 8);
        Upstream up = upstream(video, null);
        ResolvedStream stream = ResolvedStream.remote(up.url("v"), null, "Uso", video.length);
        AtomicLong clock = new AtomicLong(1_000);
        MediaCache c = cache(100 * MediaCache.MB, clock::get);
        c.prefetch("vidUSO00001@1080", "Uso", stream, 60, 10, true, MediaCache.PRIORITY_NORMAL, 10_000, () -> false);

        clock.set(2_000);
        MediaCache.Lease lease = c.lease("vidUSO00001@1080");
        assertTrue(lease.hasSeed());
        assertNotNull(lease.video());
        assertNull(lease.audio());
        assertEquals(video.length, lease.videoBytes());
        assertEquals(video.length, lease.totalVideo());
        // Emprestado = saiu do lugar definitivo (vira arquivo da sessão).
        assertFalse(Files.exists(c.dir().resolve("vidUSO00001@1080-v.bin")));
        assertEquals(1, c.entry("vidUSO00001@1080").hits(), "primeira vez que o vídeo abre");
        assertEquals(2_000, c.entry("vidUSO00001@1080").lastUsedAt());
        assertEquals(1, c.stats().inUse());

        // A sessão devolve o arquivo (completo) ao fechar.
        lease.put("v", lease.video(), video.length);
        lease.release();
        assertEquals(0, c.stats().inUse());
        CacheEntry e = c.entry("vidUSO00001@1080");
        assertTrue(e.complete());
        assertEquals(video.length, e.videoBytes());
        assertTrue(Files.isRegularFile(c.dir().resolve("vidUSO00001@1080-v.bin")));
        assertTrue(lease.video() != null && Files.isRegularFile(lease.video()));
    }

    @Test
    void sessaoSemNadaEmDiscoCriaAEntradaAoGuardar() throws Exception {
        MediaCache c = cache(100 * MediaCache.MB);
        MediaCache.Lease lease = c.lease("vidNOV00001@720");
        assertNotNull(lease);
        assertFalse(lease.hasSeed());
        assertNull(lease.video());
        assertFalse(c.has("vidNOV00001@720"));

        Path file = tempDir.resolve("sessao.bin");
        Files.write(file, bytes(1_000, 9));
        lease.describe("vidNOV00001", "Novo", "720p").expectAudio(false);
        lease.put("v", file, 0);
        lease.release();

        CacheEntry e = c.entry("vidNOV00001@720");
        assertNotNull(e);
        assertEquals(1_000, e.videoBytes());
        assertEquals("Novo", e.title());
        assertEquals("720p", e.quality());
        assertFalse(e.complete(), "sem saber o total, não dá para afirmar que está completo");
    }

    @Test
    void sessaoQueNaoDevolveNadaApagaOEmprestimo() throws Exception {
        byte[] video = bytes(300_000, 10);
        Upstream up = upstream(video, null);
        ResolvedStream stream = ResolvedStream.remote(up.url("v"), null, "Descartado", video.length);
        MediaCache c = cache(100 * MediaCache.MB);
        c.prefetch("vidDESC0001@1080", "Descartado", stream, 60, 10, true, MediaCache.PRIORITY_NORMAL, 10_000, () -> false);

        MediaCache.Lease lease = c.lease("vidDESC0001@1080");
        Path leased = lease.video();
        lease.release(); // sessão fechou sem guardar (ex.: seek para o meio)
        assertFalse(Files.exists(leased), "o arquivo da sessão não fica órfão");
        CacheEntry e = c.entry("vidDESC0001@1080");
        assertTrue(e == null || e.bytes() == 0, "sem bytes guardados, a entrada não fica mentindo");
    }

    @Test
    void quedaNoMeioDoEmprestimoDevolveOArquivoAoCache() throws Exception {
        byte[] video = bytes(300_000, 11);
        Upstream up = upstream(video, null);
        ResolvedStream stream = ResolvedStream.remote(up.url("v"), null, "Queda", video.length);
        MediaCache c = cache(100 * MediaCache.MB);
        c.prefetch("vidQUE00001@1080", "Queda", stream, 60, 10, true, MediaCache.PRIORITY_NORMAL, 10_000, () -> false);
        MediaCache.Lease lease = c.lease("vidQUE00001@1080");
        assertNotNull(lease.video());
        // "O app morreu agora": nenhum release() foi chamado.
        MediaCache afterCrash = cache(100 * MediaCache.MB);
        CacheEntry e = afterCrash.entry("vidQUE00001@1080");
        assertNotNull(e, "o manifesto guardou o empréstimo em andamento");
        assertTrue(e.complete());
        assertEquals(video.length, e.videoBytes());
        assertTrue(Files.isRegularFile(afterCrash.dir().resolve("vidQUE00001@1080-v.bin")));
        try (Stream<Path> list = Files.list(afterCrash.dir())) {
            assertEquals(0, list.filter(p -> p.getFileName().toString().endsWith(".part")).count());
        }
    }

    // ------------------------------------------------------------ pinos, prioridade e limite

    @Test
    void fixadosNaoSaemPorEspacoELruRemoveOsDemais() throws Exception {
        AtomicLong clock = new AtomicLong(1_000);
        MediaCache c = cache(100 * MediaCache.MB, clock::get);
        for (int i = 1; i <= 3; i++) {
            byte[] data = bytes(100_000, 20 + i);
            Upstream up = upstream(data, null);
            ResolvedStream s = ResolvedStream.remote(up.url("v"), null, "V" + i, data.length);
            clock.set(1_000L * i);
            MediaCache.PrefetchResult r = c.prefetch("vidPIN0000" + i + "@1080", "V" + i, s, 60, 10, true,
                    MediaCache.PRIORITY_NORMAL, 10_000, () -> false);
            assertTrue(r.complete());
        }
        assertEquals(300_000, c.stats().bytes());
        assertTrue(c.pin("vidPIN00001", true), "fixa o mais antigo");
        assertTrue(c.pinned("vidPIN00001"));
        assertEquals(1, c.stats().pinned());

        c.setMaxBytes(150_000);
        assertNotNull(c.entry("vidPIN00001@1080"), "o fixado nunca sai por falta de espaço");
        assertNull(c.entry("vidPIN00002@1080"), "o usado há mais tempo sai primeiro");
        assertNull(c.entry("vidPIN00003@1080"));
        assertEquals(100_000, c.stats().bytes());
        assertFalse(Files.exists(c.dir().resolve("vidPIN00002@1080-v.bin")));

        // Soltar o pino libera o espaço na próxima verificação.
        c.pin("vidPIN00001", false);
        c.setMaxBytes(50_000);
        assertNull(c.entry("vidPIN00001@1080"));
        assertEquals(0, c.stats().bytes());
    }

    @Test
    void prioridadeProtegidaNaoESubstituida() throws Exception {
        MediaCache c = cache(100 * MediaCache.MB);
        byte[] a = bytes(100_000, 31);
        byte[] b = bytes(100_000, 32);
        Upstream ua = upstream(a, null);
        Upstream ub = upstream(b, null);
        c.prefetch("vidPRO00001@1080", "Protegido", ResolvedStream.remote(ua.url("v"), null, "P", a.length), 60, 10, true,
                MediaCache.PRIORITY_PROTECTED, 10_000, () -> false);
        Thread.sleep(5);
        c.prefetch("vidPRO00002@1080", "Normal", ResolvedStream.remote(ub.url("v"), null, "N", b.length), 60, 10, true,
                MediaCache.PRIORITY_NORMAL, 10_000, () -> false);
        assertEquals(0, c.entry("vidPRO00001@1080").priority());
        assertEquals(MediaCache.PRIORITY_NORMAL, c.entry("vidPRO00002@1080").priority());

        c.setMaxBytes(100_000);
        assertNotNull(c.entry("vidPRO00001@1080"), "prioridade 0 não sai por espaço");
        assertNull(c.entry("vidPRO00002@1080"));
    }

    @Test
    void limparMantemFixadosEApagaOsArquivos() throws Exception {
        MediaCache c = cache(100 * MediaCache.MB);
        for (int i = 1; i <= 3; i++) {
            byte[] data = bytes(100_000, 40 + i);
            Upstream up = upstream(data, null);
            c.prefetch("vidLIM0000" + i + "@1080", "L" + i, ResolvedStream.remote(up.url("v"), null, "L", data.length),
                    60, 10, true, MediaCache.PRIORITY_NORMAL, 10_000, () -> false);
        }
        c.pin("vidLIM00002", true);
        long freed = c.clear(true);
        assertEquals(200_000, freed);
        assertNotNull(c.entry("vidLIM00002@1080"));
        assertNull(c.entry("vidLIM00001@1080"));
        assertFalse(Files.exists(c.dir().resolve("vidLIM00001@1080-v.bin")));
        assertTrue(Files.isRegularFile(c.dir().resolve("vidLIM00002@1080-v.bin")));

        long rest = c.clear(false);
        assertEquals(100_000, rest);
        assertEquals(0, c.stats().bytes());
        try (Stream<Path> list = Files.list(c.dir())) {
            assertEquals(0, list.filter(p -> p.getFileName().toString().endsWith(".bin")).count());
        }
    }

    @Test
    void removerVideoApagaTodosOsFormatos() throws Exception {
        MediaCache c = cache(100 * MediaCache.MB);
        byte[] data = bytes(100_000, 50);
        Upstream up = upstream(data, null);
        for (String q : new String[]{"720", "1080"}) {
            c.prefetch("vidMUL00001@" + q, "Multi", ResolvedStream.remote(up.url("v"), null, "M", data.length), 60, 10, true,
                    MediaCache.PRIORITY_NORMAL, 10_000, () -> false);
        }
        assertEquals(2, c.stats().entries());
        long freed = c.removeVideo("vidMUL00001");
        assertEquals(200_000, freed);
        assertEquals(0, c.stats().entries());
        assertFalse(Files.exists(c.dir().resolve("vidMUL00001@720-v.bin")));
        assertFalse(Files.exists(c.dir().resolve("vidMUL00001@1080-v.bin")));
    }

    @Test
    void emprestimoInterrompeAPreCargaDaMesmaChaveEAproveitaOQueBaixou() throws Exception {
        byte[] video = bytes(6 * 1024 * 1024, 60);
        Upstream up = upstream(video, null);
        up.chunkDelayMs = 15;
        ResolvedStream stream = ResolvedStream.remote(up.url("v"), null, "Interrompe", video.length);
        MediaCache c = cache(100 * MediaCache.MB);

        Thread prefetch = Thread.ofVirtual().start(() -> c.prefetch("vidINT00001@1080", "Interrompe", stream, 600, 10, true,
                MediaCache.PRIORITY_NORMAL, 30_000, () -> false));
        Thread.sleep(250);

        MediaCache.Lease lease = c.lease("vidINT00001@1080");
        prefetch.join(5_000);
        assertFalse(prefetch.isAlive(), "a pré-carga para logo para o vídeo tocar");
        assertTrue(lease.hasSeed(), "o relay aproveita o que a pré-carga já tinha baixado");
        assertTrue(lease.videoBytes() > 0);
        assertTrue(lease.videoBytes() < video.length);
        lease.put("v", lease.video(), video.length);
        lease.release();
        CacheEntry e = c.entry("vidINT00001@1080");
        assertNotNull(e);
        assertEquals(lease.videoBytes(), e.videoBytes());
        assertFalse(e.complete());
    }

    // ------------------------------------------------------------ resiliência do manifesto

    @Test
    void manifestoCorrompidoNaoQuebraEApagasSobras() throws Exception {
        Path dir = tempDir.resolve("cache");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("manifest.json"), "{ isto não é json", StandardCharsets.UTF_8);
        Files.write(dir.resolve("orfao-v.bin"), bytes(1_000, 70));
        Files.writeString(dir.resolve("resto.part"), "lixo", StandardCharsets.UTF_8);

        MediaCache c = cache(100 * MediaCache.MB);
        assertEquals(0, c.stats().entries());
        assertEquals(0, c.stats().bytes());
        assertFalse(Files.exists(dir.resolve("orfao-v.bin")));
        assertFalse(Files.exists(dir.resolve("resto.part")));
        // E continua utilizável.
        byte[] data = bytes(50_000, 71);
        Upstream up = upstream(data, null);
        assertTrue(c.prefetch("vidCOR00001@1080", "Depois", ResolvedStream.remote(up.url("v"), null, "D", data.length),
                60, 10, true, MediaCache.PRIORITY_NORMAL, 10_000, () -> false).complete());
    }

    @Test
    void usoDoCacheParaAAdministracao() throws Exception {
        MediaCache c = cache(100 * MediaCache.MB);
        byte[] data = bytes(100_000, 80);
        byte[] audio = bytes(30_000, 81);
        Upstream up = upstream(data, audio);
        c.prefetch("vidSTA00001@1080", "Completo", ResolvedStream.remote(up.url("v"), up.url("a"), "C", data.length),
                60, 10, true, MediaCache.PRIORITY_NORMAL, 10_000, () -> false);
        byte[] longo = bytes(4 * 1024 * 1024, 82);
        Upstream big = upstream(longo, null);
        c.prefetch("vidSTA00002@1080", "Parcial", ResolvedStream.remote(big.url("v"), null, "P", longo.length),
                400, 10, false, MediaCache.PRIORITY_NORMAL, 10_000, () -> false);
        c.pin("vidSTA00001", true);

        MediaCache.Stats st = c.stats();
        assertEquals(2, st.videos());
        assertEquals(1, st.complete());
        assertEquals(1, st.pinned());
        assertEquals(130_000 + 2L * MediaCache.MB, st.bytes());
        assertEquals(100 * MediaCache.MB, st.maxBytes());
        assertEquals(st.maxBytes() - st.bytes(), st.freeBytes());
        assertTrue(c.toString().contains("vídeos"));
    }

    // ------------------------------------------------------------ apoio

    private static final class Upstream implements AutoCloseable {
        private final HttpServer server;
        final byte[] video;
        final byte[] audio;
        final AtomicInteger requests = new AtomicInteger();
        final List<String> ranges = Collections.synchronizedList(new ArrayList<>());
        volatile int chunkDelayMs;

        Upstream(byte[] video, byte[] audio) throws IOException {
            this.video = video;
            this.audio = audio;
            server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            server.createContext("/v", ex -> handle(ex, video));
            if (audio != null) {
                server.createContext("/a", ex -> handle(ex, audio));
            }
            server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
            server.start();
        }

        String url(String track) {
            return "http://127.0.0.1:" + server.getAddress().getPort() + "/" + track;
        }

        private void handle(HttpExchange ex, byte[] data) throws IOException {
            try {
                requests.incrementAndGet();
                String range = ex.getRequestHeaders().getFirst("Range");
                if (range != null) {
                    ranges.add(range);
                }
                long start = 0;
                long end = data.length - 1;
                if (range != null && range.startsWith("bytes=")) {
                    String spec = range.substring(6);
                    int dash = spec.indexOf('-');
                    if (dash >= 0) {
                        start = Long.parseLong(spec.substring(0, dash));
                        String tail = spec.substring(dash + 1);
                        if (!tail.isEmpty()) {
                            end = Math.min(end, Long.parseLong(tail));
                        }
                    }
                }
                if (start >= data.length) {
                    ex.sendResponseHeaders(416, -1);
                    ex.close();
                    return;
                }
                long len = end - start + 1;
                ex.getResponseHeaders().set("Accept-Ranges", "bytes");
                ex.getResponseHeaders().set("Content-Range",
                        "bytes " + start + "-" + end + "/" + data.length);
                ex.sendResponseHeaders(206, len);
                try (OutputStream out = ex.getResponseBody()) {
                    int pos = (int) start;
                    int left = (int) len;
                    while (left > 0) {
                        int n = Math.min(32 * 1024, left);
                        out.write(data, pos, n);
                        out.flush();
                        pos += n;
                        left -= n;
                        int delay = chunkDelayMs;
                        if (delay > 0) {
                            try {
                                Thread.sleep(delay);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                                return;
                            }
                        }
                    }
                }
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
