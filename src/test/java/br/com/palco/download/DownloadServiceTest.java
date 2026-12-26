package br.com.palco.download;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DownloadServiceTest {

    @Test
    void lêPorcentagemDoProgressoDoYtDlp() {
        assertEquals(36.0, DownloadService.parsePercent("  36.0%"), 0.001);
        assertEquals(100.0, DownloadService.parsePercent("100.0%"), 0.001);
        assertEquals(7.5, DownloadService.parsePercent("7,5%"), 0.001);
        assertEquals(-1, DownloadService.parsePercent("N/A"), 0.001);
        assertEquals(-1, DownloadService.parsePercent(""), 0.001);
    }

    @Test
    void reconheceValoresDesconhecidosDeVelocidadeEEta() {
        assertTrue(DownloadService.isUnknown("Unknown B/s"));
        assertTrue(DownloadService.isUnknown("NA"));
        assertTrue(DownloadService.isUnknown(" "));
        assertFalse(DownloadService.isUnknown("2.35MiB/s"));
        assertFalse(DownloadService.isUnknown("00:12"));
    }

    @Test
    void comFfmpegBaixaVideoEAudioSeparados() {
        String formato = DownloadService.formatSelector(true, 1080);
        assertTrue(formato.contains("+ba[ext=m4a]"), formato);
        assertTrue(formato.contains("height<=1080"), formato);
    }

    @Test
    void semFfmpegPedeArquivoUnicoComAudio() {
        String formato = DownloadService.formatSelector(false, 1080);
        assertFalse(formato.contains("+ba"), formato);
        assertTrue(formato.contains("acodec!=none"), formato);
        assertTrue(formato.contains("vcodec!=none"), formato);
    }

    @Test
    void encontraFfmpegNaPastaBinDoApp(@TempDir Path dir) throws Exception {
        Path bin = Files.createDirectories(dir.resolve("bin"));
        boolean windows = System.getProperty("os.name", "").toLowerCase().contains("win");
        Files.writeString(bin.resolve(windows ? "ffmpeg.exe" : "ffmpeg"), "x");
        Path encontrado = DownloadService.findFfmpegDir(dir);
        assertNotNull(encontrado);
        assertEquals(bin.toAbsolutePath(), encontrado);
    }
}
