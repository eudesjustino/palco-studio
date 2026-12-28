package br.com.palco.media.engine.mpv;

import br.com.palco.media.LiveFrames;
import br.com.palco.media.PlaybackSource;
import br.com.palco.media.engine.PlaybackEngine;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Integração do motor libmpv: mídias de teste geradas com o ffmpeg (MP4 com
 * áudio, MP4 só vídeo e faixa de áudio separada — o caso DASH) tocadas de
 * verdade pela libmpv, conferindo quadros, tempo, salto, pausa, fim, parada,
 * volume/fade e a faixa de áudio externa servida por HTTP local.
 *
 * <p>Sem a libmpv instalada (ou sem o ffmpeg para gerar as mídias) os testes
 * são pulados — o CI instala a libmpv; o desenvolvedor também pode rodar sem
 * ela.</p>
 */
class MpvPlayerSessionTest {

    @TempDir
    static Path tmp;

    private static Path v8;
    private static Path v2;
    private static Path vonly;
    private static Path a8;
    private static String skipReason;

    private MpvPlayerSession session;

    @BeforeAll
    static void prepare() throws Exception {
        if (!MpvNative.available()) {
            skipReason = "libmpv indisponível: " + MpvNative.error();
            return;
        }
        if (!ffmpeg()) {
            skipReason = "ffmpeg não encontrado (necessário para gerar as mídias de teste)";
            return;
        }
        // Sem placa de som (sandbox/CI): a saída "null" decodifica o áudio sem
        // dispositivo, o que permite conferir a faixa de áudio externa do DASH.
        System.setProperty("palco.mpv.ao", "null");
        v8 = ffmpeg("-f", "lavfi", "-i", "testsrc=size=320x240:rate=25:duration=8",
                "-f", "lavfi", "-i", "sine=frequency=440:duration=8",
                "-c:v", "libx264", "-pix_fmt", "yuv420p", "-g", "25", "-c:a", "aac", "-b:a", "64k",
                "-movflags", "+faststart", "-shortest", tmp.resolve("v8.mp4").toString());
        v2 = ffmpeg("-f", "lavfi", "-i", "testsrc2=size=320x240:rate=25:duration=2",
                "-c:v", "libx264", "-pix_fmt", "yuv420p", "-g", "25",
                "-movflags", "+faststart", "-shortest", tmp.resolve("v2.mp4").toString());
        vonly = ffmpeg("-i", v8.toString(), "-an", "-c:v", "copy", tmp.resolve("vonly.mp4").toString());
        a8 = ffmpeg("-i", v8.toString(), "-vn", "-c:a", "copy", tmp.resolve("a8.m4a").toString());
    }

    @AfterEach
    void tearDown() {
        if (session != null) {
            session.release();
            session = null;
        }
    }

    private static boolean ffmpeg() {
        try {
            Process p = new ProcessBuilder("ffmpeg", "-version").redirectErrorStream(true).start();
            p.getInputStream().readAllBytes();
            return p.waitFor(10, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private static Path ffmpeg(String... args) throws Exception {
        List<String> cmd = new java.util.ArrayList<>();
        cmd.add("ffmpeg");
        cmd.add("-hide_banner");
        cmd.add("-loglevel");
        cmd.add("error");
        cmd.add("-y");
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes());
        assertTrue(p.waitFor(60, TimeUnit.SECONDS) && p.exitValue() == 0, "ffmpeg falhou: " + out);
        return Path.of(args[args.length - 1]);
    }

    private void assumeReady() {
        Assumptions.assumeTrue(skipReason == null, skipReason == null ? "" : skipReason);
    }

    private MpvPlayerSession open(LiveFrames frames, boolean silent, Recorder rec) {
        session = new MpvPlayerSession(MpvNative.library(), frames, "teste", silent, rec);
        return session;
    }

    private static boolean waitUntil(BooleanSupplier condition, long timeoutMs) {
        long end = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < end) {
            if (condition.getAsBoolean()) {
                return true;
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return condition.getAsBoolean();
    }

    // ------------------------------------------------------------------ testes

    @Test
    void tocaArquivoLocalEntregaQuadrosETempoAvança() throws Exception {
        assumeReady();
        LiveFrames frames = new LiveFrames();
        Recorder rec = new Recorder();
        MpvPlayerSession s = open(frames, false, rec);
        assertTrue(s.engineVersion().startsWith("libmpv"), "versão: " + s.engineVersion());
        assertEquals("mpv", s.engineName());

        assertTrue(s.play(PlaybackSource.local(v8), 80));
        assertTrue(rec.playing.await(5, TimeUnit.SECONDS), "não começou a tocar");
        assertTrue(waitUntil(() -> frames.frameCount() > 0, 5_000), "nenhum quadro entregue ao LiveFrames");
        assertTrue(waitUntil(() -> rec.lastTime.get() >= 600, 5_000), "o tempo não avançou: " + rec.lastTime.get());
        assertTrue(waitUntil(() -> rec.length.get() >= 7_000 && rec.length.get() <= 9_000, 3_000),
                "duração inesperada: " + rec.length.get());
        assertTrue(s.isPlaying());
        assertFalse(s.isPaused());
        assertTrue(s.time() >= 500, "time() = " + s.time());
        assertEquals(0, rec.errorCount.get());
    }

    @Test
    void iniciaNoPontoPedidoSemSeek() throws Exception {
        assumeReady();
        LiveFrames frames = new LiveFrames();
        Recorder rec = new Recorder();
        MpvPlayerSession s = open(frames, false, rec);
        assertTrue(s.play(PlaybackSource.local(v8), 80, 4_000));
        assertTrue(rec.playing.await(5, TimeUnit.SECONDS), "não começou a tocar");
        assertTrue(waitUntil(() -> rec.lastTime.get() >= 3_900, 5_000),
                "não abriu no ponto pedido: " + rec.lastTime.get());
        assertTrue(rec.lastTime.get() < 6_000, "abriu longe demais: " + rec.lastTime.get());
    }

    @Test
    void iniciaNoPontoPedidoPorSeekExato() throws Exception {
        assumeReady();
        LiveFrames frames = new LiveFrames();
        Recorder rec = new Recorder();
        MpvPlayerSession s = open(frames, false, rec);
        assertTrue(s.play(PlaybackSource.local(v8), 80, 5_000, true));
        assertTrue(rec.playing.await(5, TimeUnit.SECONDS), "não começou a tocar");
        assertTrue(waitUntil(() -> rec.lastTime.get() >= 4_900 && rec.lastTime.get() < 7_000, 6_000),
                "salto exato não chegou: " + rec.lastTime.get());
    }

    @Test
    void seekSaltaParaOPonto() throws Exception {
        assumeReady();
        LiveFrames frames = new LiveFrames();
        Recorder rec = new Recorder();
        MpvPlayerSession s = open(frames, false, rec);
        assertTrue(s.play(PlaybackSource.local(v8), 80));
        assertTrue(waitUntil(() -> rec.lastTime.get() >= 300, 5_000));
        s.seek(5_500);
        assertTrue(waitUntil(() -> rec.lastTime.get() >= 5_400 && rec.lastTime.get() < 7_500, 5_000),
                "seek não chegou: " + rec.lastTime.get());
        assertTrue(waitUntil(() -> frames.frameCount() > 5, 3_000), "sem quadros depois do seek");
    }

    @Test
    void pausaRetomaEPara() throws Exception {
        assumeReady();
        LiveFrames frames = new LiveFrames();
        Recorder rec = new Recorder();
        MpvPlayerSession s = open(frames, false, rec);
        assertTrue(s.play(PlaybackSource.local(v8), 80));
        assertTrue(waitUntil(() -> rec.lastTime.get() >= 400, 5_000));

        s.pause();
        assertTrue(waitUntil(s::isPaused, 3_000), "não pausou");
        assertTrue(rec.paused.await(3, TimeUnit.SECONDS));
        assertFalse(s.isPlaying());
        long t1 = rec.lastTime.get();
        Thread.sleep(400);
        long t2 = rec.lastTime.get();
        assertTrue(t2 - t1 <= 300, "o tempo andou pausado: " + t1 + " -> " + t2);

        s.togglePause();
        assertTrue(waitUntil(s::isPlaying, 3_000), "não retomou");
        assertTrue(waitUntil(() -> rec.lastTime.get() > t2 + 200, 4_000), "o tempo não voltou a andar");

        s.stop();
        assertTrue(rec.stopped.await(4, TimeUnit.SECONDS), "parada não avisada");
        assertTrue(s.isStopRequested());
        assertFalse(s.isPlaying());
        assertEquals(0, rec.errorCount.get());
    }

    @Test
    void fimDaMidiaDisparaOnFinished() throws Exception {
        assumeReady();
        LiveFrames frames = new LiveFrames();
        Recorder rec = new Recorder();
        MpvPlayerSession s = open(frames, false, rec);
        assertTrue(s.play(PlaybackSource.local(v2), 80));
        assertTrue(rec.playing.await(5, TimeUnit.SECONDS));
        assertTrue(rec.finished.await(8, TimeUnit.SECONDS), "fim da mídia não avisado");
        assertFalse(s.isPlaying());
        assertEquals(0, rec.errorCount.get());
        assertEquals(0, rec.stoppedCount.get(), "fim natural não é parada pedida");
    }

    @Test
    void fimSemDispositivoDeAudioNaoViraErro() throws Exception {
        assumeReady();
        // Sem -Dpalco.mpv.ao (como em produção): numa máquina sem placa de som
        // (sandbox/CI) o mpv cai na saída nula e o arquivo termina normalmente —
        // o fim não pode chegar como erro (senão o Palco repetiria o vídeo).
        String previous = System.getProperty("palco.mpv.ao");
        System.clearProperty("palco.mpv.ao");
        try {
            LiveFrames frames = new LiveFrames();
            Recorder rec = new Recorder();
            MpvPlayerSession s = open(frames, false, rec);
            assertTrue(s.play(PlaybackSource.local(v2), 80));
            assertTrue(rec.playing.await(5, TimeUnit.SECONDS), "não começou a tocar");
            assertTrue(rec.finished.await(10, TimeUnit.SECONDS), "fim da mídia não avisado");
            assertTrue(waitUntil(() -> frames.frameCount() > 0, 3_000), "sem quadros");
            assertEquals(0, rec.errorCount.get(), "o fim natural não pode ser tratado como erro");
        } finally {
            System.setProperty("palco.mpv.ao", previous == null ? "null" : previous);
        }
    }

    @Test
    void sessaoDeProducaoAbreUmaSaidaDeAudioDeVerdade() throws Exception {
        assumeReady();
        // Regressão do "vídeo toca sem som": com -Dpalco.mpv.ao=auto (o valor
        // antigo de produção) o mpv respondia "Audio output auto not found!" e
        // caía calado na saída nula. Em produção a opção ao não é imposta: vale
        // a escolha automática do mpv (wasapi no Windows, pulse/alsa no Linux).
        String previous = System.getProperty("palco.mpv.ao");
        System.clearProperty("palco.mpv.ao");
        try {
            LiveFrames frames = new LiveFrames();
            Recorder rec = new Recorder();
            MpvPlayerSession s = open(frames, false, rec);
            assertTrue(s.play(PlaybackSource.local(v8), 80));
            assertTrue(rec.playing.await(5, TimeUnit.SECONDS), "não começou a tocar");
            assertTrue(waitUntil(() -> !s.propertyString("current-ao").isBlank(), 5_000),
                    "nenhuma saída de áudio aberta");
            String ao = s.propertyString("current-ao").toLowerCase(java.util.Locale.ROOT);
            assertFalse(ao.equals("auto"), "driver inexistente escolhido: " + ao);
            assertFalse(s.propertyString("ao").toLowerCase(java.util.Locale.ROOT).contains("auto"),
                    "a opção ao não pode conter 'auto': '" + s.propertyString("ao") + "'");
            assertTrue(waitUntil(() -> "aac".equalsIgnoreCase(s.propertyString("audio-codec-name")), 5_000),
                    "faixa de áudio não carregou: '" + s.propertyString("audio-codec-name") + "'");
            assertTrue(waitUntil(() -> s.mpvVolume() > 70, 3_000), "volume não chegou ao player: " + s.mpvVolume());
            assertEquals(0, rec.errorCount.get());
        } finally {
            System.setProperty("palco.mpv.ao", previous == null ? "null" : previous);
        }
    }

    @Test
    void valorAutoEmPalcoMpvAoEhIgnorado() throws Exception {
        assumeReady();
        // Um -Dpalco.mpv.ao=auto vindo de fora (atalho antigo, script) não pode
        // deixar o vídeo mudo: o valor é descartado e o mpv escolhe sozinho.
        String previous = System.getProperty("palco.mpv.ao");
        System.setProperty("palco.mpv.ao", "auto");
        try {
            LiveFrames frames = new LiveFrames();
            Recorder rec = new Recorder();
            MpvPlayerSession s = open(frames, false, rec);
            assertTrue(s.play(PlaybackSource.local(v8), 80));
            assertTrue(rec.playing.await(5, TimeUnit.SECONDS), "não começou a tocar");
            assertTrue(waitUntil(() -> !s.propertyString("current-ao").isBlank(), 5_000),
                    "nenhuma saída de áudio aberta");
            assertFalse("auto".equalsIgnoreCase(s.propertyString("current-ao")),
                    "driver inexistente escolhido: " + s.propertyString("current-ao"));
            assertFalse(s.propertyString("ao").toLowerCase(java.util.Locale.ROOT).contains("auto"),
                    "a opção ao não pode conter 'auto': '" + s.propertyString("ao") + "'");
            assertEquals(0, rec.errorCount.get());
        } finally {
            System.setProperty("palco.mpv.ao", previous == null ? "null" : previous);
        }
    }

    @Test
    void volumeMudoEFade() throws Exception {
        assumeReady();
        LiveFrames frames = new LiveFrames();
        Recorder rec = new Recorder();
        MpvPlayerSession s = open(frames, false, rec);
        assertTrue(s.play(PlaybackSource.local(v8), 55));
        assertTrue(rec.playing.await(5, TimeUnit.SECONDS));
        assertTrue(waitUntil(() -> Math.abs(s.mpvVolume() - 55) < 1.5, 3_000), "volume no mpv: " + s.mpvVolume());
        assertEquals(55, s.volume());

        s.setMute(true);
        assertTrue(s.isMuted());
        assertTrue(waitUntil(() -> "yes".equals(s.propertyString("mute")), 3_000), "mudo não aplicado");
        s.setMute(false);
        assertTrue(waitUntil(() -> "no".equals(s.propertyString("mute")), 3_000), "mudo não removido");

        s.setVolume(80);
        assertTrue(waitUntil(() -> Math.abs(s.mpvVolume() - 80) < 1.5, 3_000));
        s.fadeOutVolume(320);
        assertTrue(waitUntil(() -> s.mpvVolume() <= 2.0, 3_000), "fade não chegou a zero: " + s.mpvVolume());
    }

    @Test
    void sessaoMudaNaoCriaSaidaDeAudio() throws Exception {
        assumeReady();
        LiveFrames frames = new LiveFrames();
        Recorder rec = new Recorder();
        MpvPlayerSession s = open(frames, true, rec);
        assertTrue(s.play(PlaybackSource.local(v8), 80));
        assertTrue(rec.playing.await(5, TimeUnit.SECONDS));
        assertTrue(waitUntil(() -> frames.frameCount() > 0, 5_000));
        s.setVolume(10);
        s.fadeOutVolume(100);
        Thread.sleep(200);
        // Sessão sem áudio (espelho do show): o volume nunca é escrito no mpv.
        assertEquals(100.0, s.mpvVolume(), 1.0, "o volume não deveria ser mexido numa sessão muda");
        assertTrue(waitUntil(() -> "null".equalsIgnoreCase(s.propertyString("current-ao")), 3_000),
                "sessão muda deveria usar a saída nula: '" + s.propertyString("current-ao") + "'");
        assertEquals(0, rec.errorCount.get());
    }

    @Test
    void faixaDeAudioExternaDoDash() throws Exception {
        assumeReady();
        byte[] video = Files.readAllBytes(vonly);
        byte[] audio = Files.readAllBytes(a8);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "video/mp4");
            exchange.sendResponseHeaders(200, video.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(video);
            }
        });
        server.createContext("/a", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "audio/mp4");
            exchange.sendResponseHeaders(200, audio.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(audio);
            }
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            LiveFrames frames = new LiveFrames();
            Recorder rec = new Recorder();
            MpvPlayerSession s = open(frames, false, rec);
            PlaybackSource source = PlaybackSource.online(
                    "http://127.0.0.1:" + port + "/v", "http://127.0.0.1:" + port + "/a", video.length + audio.length);
            assertTrue(s.play(source, 80));
            assertTrue(rec.playing.await(6, TimeUnit.SECONDS), "não começou a tocar");
            assertTrue(waitUntil(() -> frames.frameCount() > 0, 6_000), "sem quadros do vídeo");
            assertTrue(waitUntil(() -> "aac".equalsIgnoreCase(s.propertyString("audio-codec-name")), 5_000),
                    "faixa de áudio externa não carregou: '" + s.propertyString("audio-codec-name") + "'");
            assertTrue(waitUntil(() -> rec.lastTime.get() >= 400, 5_000));
            assertEquals(0, rec.errorCount.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void midiaInexistenteDisparaOnError() throws Exception {
        assumeReady();
        LiveFrames frames = new LiveFrames();
        Recorder rec = new Recorder();
        MpvPlayerSession s = open(frames, false, rec);
        assertTrue(s.play(PlaybackSource.local(tmp.resolve("nao-existe.mp4")), 80));
        assertTrue(rec.errors.await(6, TimeUnit.SECONDS) || rec.finished.await(1, TimeUnit.SECONDS),
                "nem erro nem fim foram avisados");
        assertFalse(s.isPlaying());
    }

    @Test
    void duasSessoesTocamAoMesmoTempo() throws Exception {
        assumeReady();
        LiveFrames f1 = new LiveFrames();
        LiveFrames f2 = new LiveFrames();
        Recorder r1 = new Recorder();
        Recorder r2 = new Recorder();
        MpvPlayerSession s1 = new MpvPlayerSession(MpvNative.library(), f1, "a", false, r1);
        MpvPlayerSession s2 = new MpvPlayerSession(MpvNative.library(), f2, "b", true, r2);
        try {
            assertTrue(s1.play(PlaybackSource.local(v8), 80));
            assertTrue(s2.play(PlaybackSource.local(v2), 80));
            assertTrue(r1.playing.await(5, TimeUnit.SECONDS));
            assertTrue(r2.playing.await(5, TimeUnit.SECONDS));
            assertTrue(waitUntil(() -> f1.frameCount() > 0 && f2.frameCount() > 0, 5_000));
            assertTrue(waitUntil(() -> r1.lastTime.get() >= 300, 5_000));
            assertTrue(r2.finished.await(8, TimeUnit.SECONDS), "a sessão curta não terminou");
            assertTrue(s1.isPlaying(), "a sessão longa não pode ser afetada pela curta");
            assertNotNull(s1.engineVersion());
        } finally {
            s1.release();
            s2.release();
        }
    }

    // ------------------------------------------------------------------ auxiliar

    /** Registra os eventos entregues pelo motor. */
    static final class Recorder implements PlaybackEngine.Listener {
        final CountDownLatch playing = new CountDownLatch(1);
        final CountDownLatch paused = new CountDownLatch(1);
        final CountDownLatch stopped = new CountDownLatch(1);
        final CountDownLatch finished = new CountDownLatch(1);
        final CountDownLatch errors = new CountDownLatch(1);
        final AtomicInteger playingCount = new AtomicInteger();
        final AtomicInteger pausedCount = new AtomicInteger();
        final AtomicInteger stoppedCount = new AtomicInteger();
        final AtomicInteger finishedCount = new AtomicInteger();
        final AtomicInteger errorCount = new AtomicInteger();
        final AtomicLong lastTime = new AtomicLong(-1);
        final AtomicLong length = new AtomicLong(-1);
        final List<Long> times = new CopyOnWriteArrayList<>();
        final AtomicInteger bufferingEvents = new AtomicInteger();

        @Override
        public void onPlaying() {
            playingCount.incrementAndGet();
            playing.countDown();
        }

        @Override
        public void onPaused() {
            pausedCount.incrementAndGet();
            paused.countDown();
        }

        @Override
        public void onStopped() {
            stoppedCount.incrementAndGet();
            stopped.countDown();
        }

        @Override
        public void onFinished() {
            finishedCount.incrementAndGet();
            finished.countDown();
        }

        @Override
        public void onTime(long millis) {
            lastTime.set(millis);
            times.add(millis);
        }

        @Override
        public void onLength(long millis) {
            length.set(millis);
        }

        @Override
        public void onError() {
            errorCount.incrementAndGet();
            errors.countDown();
        }

        @Override
        public void onBuffering(float percent) {
            bufferingEvents.incrementAndGet();
        }
    }
}
