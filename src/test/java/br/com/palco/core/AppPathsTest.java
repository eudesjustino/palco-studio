package br.com.palco.core;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AppPathsTest {

    @TempDir
    Path tempDir;

    @AfterEach
    void limparPropriedades() {
        System.clearProperty("palco.dataDir");
        System.clearProperty("palco.home");
    }

    @Test
    void respeitaPropriedadesDeDiretorio() throws Exception {
        Path data = tempDir.resolve("dados");
        Path home = tempDir.resolve("app");
        System.setProperty("palco.dataDir", data.toString());
        System.setProperty("palco.home", home.toString());
        AppPaths paths = AppPaths.create();
        assertEquals(data.toAbsolutePath().normalize(), paths.dataDir());
        assertEquals(home.toAbsolutePath().normalize(), paths.appHome());
        assertEquals(data.resolve("settings.json").toAbsolutePath().normalize(), paths.settingsFile());
        assertEquals(data.resolve("downloads").toAbsolutePath().normalize(), paths.downloadsDir());
        assertEquals(data.resolve("downloads.json").toAbsolutePath().normalize(), paths.downloadsIndex());
        assertEquals(data.resolve("thumbnails").toAbsolutePath().normalize(), paths.thumbnailsDir());
        paths.createDirectories();
        assertTrue(Files.isDirectory(paths.downloadsDir()));
        assertTrue(Files.isDirectory(paths.thumbnailsDir()));
        assertTrue(Files.isDirectory(paths.tmpDir()));
        assertTrue(Files.isDirectory(paths.logsDir()));
    }

    @Test
    void resolveDownloadDirUsaConfiguracaoOuPadrao() {
        Path data = tempDir.resolve("dados");
        System.setProperty("palco.dataDir", data.toString());
        System.setProperty("palco.home", tempDir.toString());
        AppPaths paths = AppPaths.create();
        assertEquals(paths.downloadsDir(), paths.resolveDownloadDir(""));
        assertEquals(Path.of("/tmp/meus-videos").toAbsolutePath().normalize(), paths.resolveDownloadDir("/tmp/meus-videos"));
    }

    @Test
    void pastaDeDownloadDoDiaFicaDentroDaPastaConfigurada() {
        Path data = tempDir.resolve("dados");
        System.setProperty("palco.dataDir", data.toString());
        System.setProperty("palco.home", tempDir.toString());
        AppPaths paths = AppPaths.create();
        LocalDate dia = LocalDate.of(2026, 12, 25);
        assertEquals(paths.downloadsDir().resolve("2026-12-25"), paths.dailyDownloadDir("", dia));
        assertEquals(Path.of("/tmp/meus-videos").toAbsolutePath().normalize().resolve("2026-12-25"),
                paths.dailyDownloadDir("/tmp/meus-videos", dia));
    }
}
