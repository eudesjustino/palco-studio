package br.com.palco.ytdlp;

import br.com.palco.core.AppPaths;
import br.com.palco.core.AppSettings;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class YtDlpUpdaterTest {

    @Test
    void extraiTagDoRedirecionamentoDoGitHub() {
        assertEquals("2026.12.12",
                YtDlpUpdater.tagFromLocation("https://github.com/yt-dlp/yt-dlp/releases/tag/2026.12.12"));
        assertEquals("2025.01.26",
                YtDlpUpdater.tagFromLocation("https://github.com/yt-dlp/yt-dlp/releases/tag/2025.01.26?expanded=true"));
        assertEquals("2026.12.12", YtDlpUpdater.tagFromLocation(
                "https://github.com/yt-dlp/yt-dlp/releases/tag/2026.12.12/download/yt-dlp.exe"));
        assertNull(YtDlpUpdater.tagFromLocation("https://github.com/yt-dlp/yt-dlp/releases"));
        assertNull(YtDlpUpdater.tagFromLocation(null));
    }

    @Test
    void comparaVersoesPorPartesNumericas() {
        assertTrue(YtDlpUpdater.compareVersions("2026.12.12", "2026.11.24") > 0);
        assertTrue(YtDlpUpdater.compareVersions("2026.11.24", "2026.12.12") < 0);
        assertEquals(0, YtDlpUpdater.compareVersions("2026.12.12", "v2026.12.12"));
        assertTrue(YtDlpUpdater.compareVersions("2026.12.12", "2026.12.9") > 0);
        assertTrue(YtDlpUpdater.compareVersions("2026.12.12.1", "2026.12.12") > 0);
        assertTrue(YtDlpUpdater.compareVersions("2026.12", "2026.12.0") == 0);
    }

    @Test
    void nuncaSugereRebaixar() {
        assertTrue(YtDlpUpdater.isNewer("2026.12.12", "2026.11.24"));
        assertFalse(YtDlpUpdater.isNewer("2025.01.26", "2026.12.12"));
        assertFalse(YtDlpUpdater.isNewer("2026.12.12", "2026.12.12"));
        assertFalse(YtDlpUpdater.isNewer("", "2026.12.12"));
        assertFalse(YtDlpUpdater.isNewer(null, "2026.12.12"));
        assertTrue(YtDlpUpdater.isNewer("2026.12.12", ""));
    }

    @Test
    void alvoPadraoEhBinDaPastaDoAppOuCaminhoConfigurado(@TempDir Path temp) {
        String oldData = System.getProperty("palco.dataDir");
        String oldHome = System.getProperty("palco.home");
        try {
            System.setProperty("palco.dataDir", temp.resolve("dados").toString());
            System.setProperty("palco.home", temp.resolve("app").toString());
            AppPaths paths = AppPaths.create();
            AppSettings settings = new AppSettings();

            YtDlpUpdater updater = new YtDlpUpdater(paths, () -> settings);
            Path expected = temp.resolve("app").resolve("bin").resolve(YtDlpUpdater.assetName()).toAbsolutePath();
            assertEquals(expected.normalize(), updater.target().normalize());

            Path custom = temp.resolve("meu").resolve("yt-dlp.exe");
            settings.ytDlpPath = custom.toString();
            assertEquals(custom.toAbsolutePath().normalize(), updater.target().normalize());
        } finally {
            restore("palco.dataDir", oldData);
            restore("palco.home", oldHome);
        }
    }

    @Test
    void cookiesAutomaticosSoEntramQuandoNaoHaConfiguracao(@TempDir Path temp) throws Exception {
        String oldData = System.getProperty("palco.dataDir");
        String oldHome = System.getProperty("palco.home");
        try {
            System.setProperty("palco.dataDir", temp.resolve("dados").toString());
            System.setProperty("palco.home", temp.resolve("app").toString());
            AppSettings settings = new AppSettings();
            YtDlp ytDlp = new YtDlp(AppPaths.create(), () -> settings);
            assertTrue(ytDlp.authOptions().isEmpty(), "sem arquivo automático e sem configuração: nada de cookies");

            // Com o arquivo de cookies automático do Palco (exportado do navegador padrão),
            // ele é usado em todas as chamadas — sem o operador configurar nada.
            Path file = ytDlp.cookies().file();
            java.nio.file.Files.createDirectories(file.getParent());
            java.nio.file.Files.writeString(file, "# Netscape HTTP Cookie File\n"
                    + ".youtube.com\tTRUE\t/\tTRUE\t0\tPREF\tf6=1\n");
            assertEquals(List.of("--cookies", file.toString()), ytDlp.authOptions());
            assertEquals(List.of("--cookies", file.toString()), ytDlp.autoCookieOptions());

            // Configuração manual (legado) continua tendo prioridade.
            settings.cookiesFromBrowser = "firefox";
            assertEquals(List.of("--cookies-from-browser", "firefox"), ytDlp.authOptions());
            // Já configurado: não tenta o navegador padrão por cima.
            assertTrue(ytDlp.autoCookieOptions().isEmpty());
        } finally {
            restore("palco.dataDir", oldData);
            restore("palco.home", oldHome);
        }
    }

    @Test
    void reconheceMensagensDeVerificacaoDoYouTube() {
        assertTrue(YtDlp.isBotCheck("ERROR: [youtube] abc: Sign in to confirm you’re not a bot. Use --cookies-from-browser"));
        assertTrue(YtDlp.isBotCheck("ERROR: Sign in to confirm your age"));
        assertTrue(YtDlp.isBotCheck("Please sign in to continue"));
        assertFalse(YtDlp.isBotCheck("ERROR: Video unavailable"));
        assertFalse(YtDlp.isBotCheck(""));
        assertFalse(YtDlp.isBotCheck(null));
        String friendly = YtDlp.friendlyError("ERROR: Sign in to confirm you're not a bot");
        assertTrue(friendly.contains("navegador padrão"));
        assertTrue(friendly.contains("cookies"));
    }

    private static void restore(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }
}
