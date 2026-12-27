package br.com.palco.media;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Funções puras da rodada 14: qualidade manual (altura escolhida na tela do
 * operador), resolução aproximada e rótulo do formato do stream mostrado na
 * telemetria do show.
 */
class ShowTelemetryTest {

    @Test
    void qualidadeManualZeroEhAutomatica() {
        assertEquals(0, PlaybackService.manualHeight(0, 1080));
        assertEquals(0, PlaybackService.manualHeight(-1, 1080));
    }

    @Test
    void qualidadeManualNaoPassaDoMaximoDaAdministracao() {
        assertEquals(720, PlaybackService.manualHeight(720, 1080));
        assertEquals(1080, PlaybackService.manualHeight(1440, 1080), "acima do máximo vale o máximo");
        assertEquals(1080, PlaybackService.manualHeight(2160, 1080));
    }

    @Test
    void qualidadeManualTemPisoDe360p() {
        assertEquals(360, PlaybackService.manualHeight(240, 1080));
        assertEquals(360, PlaybackService.manualHeight(1, 1080));
    }

    @Test
    void qualidadeManualComMaximoZeroOuPequeno() {
        assertEquals(480, PlaybackService.manualHeight(480, 0), "sem máximo definido, vale o pedido");
        assertEquals(360, PlaybackService.manualHeight(480, 240), "máximo abaixo do piso: vale o piso");
    }

    @Test
    void resolucaoAproximadaPorAltura() {
        assertEquals("1920×1080", PlaybackService.resolutionFor(1080));
        assertEquals("1280×720", PlaybackService.resolutionFor(720));
        assertEquals("854×480", PlaybackService.resolutionFor(480));
        assertEquals("640×360", PlaybackService.resolutionFor(360));
        assertEquals("2560×1440", PlaybackService.resolutionFor(1440));
        assertEquals("3840×2160", PlaybackService.resolutionFor(2160));
        assertEquals("?×300", PlaybackService.resolutionFor(300));
        assertEquals("—", PlaybackService.resolutionFor(0));
    }

    @Test
    void conteinerVemDoParametroMime() {
        assertEquals("mp4", PlaybackService.containerOf(
                "https://rr1.googlevideo.com/videoplayback?expire=1&mime=video%2Fmp4&dur=10"));
        assertEquals("mp4", PlaybackService.containerOf("https://rr1.googlevideo.com/videoplayback?mime=audio%2Fmp4"));
        assertEquals("webm", PlaybackService.containerOf("https://rr1.googlevideo.com/videoplayback?mime=video%2Fwebm&x=1"));
        assertEquals("mp4", PlaybackService.containerOf("https://rr1.googlevideo.com/videoplayback?mime=video/mp4"));
    }

    @Test
    void conteinerVemDaExtensaoQuandoNaoHaMime() {
        assertEquals("mp4", PlaybackService.containerOf("file:///home/user/video.MP4"));
        assertEquals("mkv", PlaybackService.containerOf("https://exemplo.com/a/b.mkv?token=1"));
        assertNull(PlaybackService.containerOf("https://exemplo.com/a/b"));
        assertNull(PlaybackService.containerOf(null));
        assertNull(PlaybackService.containerOf("   "));
    }

    @Test
    void formatoDashComAudioSeparado() {
        ResolvedStream stream = ResolvedStream.remote(
                "https://rr1.googlevideo.com/videoplayback?mime=video%2Fmp4",
                "https://rr1.googlevideo.com/videoplayback?mime=audio%2Fmp4", "t", 1000);
        assertEquals("DASH (vídeo mp4 + áudio mp4)", PlaybackService.streamFormatLabel(stream));
    }

    @Test
    void formatoArquivoUnicoSemAudioSeparado() {
        ResolvedStream stream = ResolvedStream.remote(
                "https://rr1.googlevideo.com/videoplayback?mime=video%2Fmp4", null, "t", 1000);
        assertEquals("arquivo único mp4", PlaybackService.streamFormatLabel(stream));
    }

    @Test
    void formatoArquivoLocal() {
        assertEquals("arquivo local MP4", PlaybackService.streamFormatLabel(
                ResolvedStream.local(Path.of("/tmp/video.mp4"), "t")));
        assertEquals("arquivo local", PlaybackService.streamFormatLabel(
                ResolvedStream.local(Path.of("/tmp/video"), "t")));
    }

    @Test
    void formatoSemStream() {
        assertEquals("—", PlaybackService.streamFormatLabel(null));
    }
}
