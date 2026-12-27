package br.com.palco.ytdlp;

import br.com.palco.core.AppPaths;
import br.com.palco.core.AppSettings;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Rodada 15 — arquivo de cookies automático do Palco: o app exporta os cookies
 * do navegador padrão para {@code <pasta de dados>/cookies.txt} (sem o operador
 * configurar nada) e passa esse arquivo ao yt-dlp em todas as chamadas.
 */
class AutoCookiesTest {

    @TempDir
    Path temp;

    @AfterEach
    void limpar() {
        System.clearProperty("palco.dataDir");
        System.clearProperty("palco.home");
    }

    /** yt-dlp de mentira: responde --version e, na exportação, grava cookies no arquivo de --cookies. */
    private Path fakeYtDlp(Path log, Path emptyMarker) throws Exception {
        Assumptions.assumeFalse(System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"),
                "o yt-dlp falso é um script de shell");
        Path script = temp.resolve("yt-dlp-falso");
        Files.writeString(script, "#!/bin/sh\n"
                + "if [ \"$1\" = \"--version\" ]; then echo \"2026.12.12\"; exit 0; fi\n"
                + "echo \"$@\" >> \"" + log + "\"\n"
                + "out=\"\"; prev=\"\"\n"
                + "for a in \"$@\"; do\n"
                + "  if [ \"$prev\" = \"--cookies\" ]; then out=\"$a\"; fi\n"
                + "  prev=\"$a\"\n"
                + "done\n"
                + "if [ -n \"$out\" ]; then\n"
                + "  printf '# Netscape HTTP Cookie File\\n' > \"$out\"\n"
                + "  if [ ! -f \"" + emptyMarker + "\" ]; then\n"
                + "    printf '.youtube.com\\tTRUE\\t/\\tTRUE\\t0\\tPREF\\tf6=40000000\\n' >> \"$out\"\n"
                + "    printf '.youtube.com\\tTRUE\\t/\\tFALSE\\t0\\tSID\\tabc123\\n' >> \"$out\"\n"
                + "  fi\n"
                + "fi\n"
                + "exit 0\n");
        script.toFile().setExecutable(true);
        return script;
    }

    private YtDlp ytDlp(Path fake, AppSettings settings) {
        System.setProperty("palco.dataDir", temp.resolve("dados").toString());
        System.setProperty("palco.home", temp.resolve("app").toString());
        return new YtDlp(AppPaths.create(), () -> settings);
    }

    @Test
    void exportaOsCookiesDoNavegadorParaOArquivoProprio() throws Exception {
        Path log = temp.resolve("ytdlp.log");
        Path empty = temp.resolve("vazio");
        Path fake = fakeYtDlp(log, empty);
        AppSettings settings = new AppSettings();
        settings.ytDlpPath = fake.toString();
        YtDlp ytDlp = ytDlp(fake, settings);
        AutoCookies cookies = new AutoCookies(ytDlp, temp.resolve("dados"), () -> Optional.of("chromium"));

        assertFalse(cookies.available(), "antes de exportar não há arquivo");
        assertTrue(cookies.options().isEmpty());
        assertTrue(cookies.refresh(true), "a exportação do navegador deve dar certo");
        assertTrue(cookies.available());
        assertEquals(2, AutoCookies.countCookies(cookies.file()));
        assertEquals(temp.resolve("dados").toAbsolutePath().resolve("cookies.txt"), cookies.file());
        assertEquals(List.of("--cookies", cookies.file().toString()), cookies.options());
        assertEquals("chromium", cookies.lastBrowser());
        String args = Files.readString(log);
        assertTrue(args.contains("--cookies-from-browser chromium"), args);
        assertTrue(args.contains("--load-info-json"), "a exportação não depende de acessar a internet: " + args);
        assertTrue(args.contains("--skip-download"), args);
        assertTrue(cookies.fresh());
    }

    @Test
    void semNavegadorNaoQuebraESegueSemArquivo() throws Exception {
        Path fake = fakeYtDlp(temp.resolve("ytdlp.log"), temp.resolve("vazio"));
        AppSettings settings = new AppSettings();
        settings.ytDlpPath = fake.toString();
        YtDlp ytDlp = ytDlp(fake, settings);
        AutoCookies cookies = new AutoCookies(ytDlp, temp.resolve("dados"), Optional::empty);
        assertFalse(cookies.refresh(true));
        assertFalse(cookies.available());
        assertTrue(cookies.options().isEmpty());
        cookies.ensureFresh(); // não lança
    }

    @Test
    void navegadorSemCookiesMantemOArquivoAnterior() throws Exception {
        Path empty = temp.resolve("vazio");
        Path fake = fakeYtDlp(temp.resolve("ytdlp.log"), empty);
        AppSettings settings = new AppSettings();
        settings.ytDlpPath = fake.toString();
        YtDlp ytDlp = ytDlp(fake, settings);
        AutoCookies cookies = new AutoCookies(ytDlp, temp.resolve("dados"), () -> Optional.of("chrome"));
        assertTrue(cookies.refresh(true));
        Files.writeString(empty, "1"); // agora o navegador não devolve cookies
        assertFalse(cookies.refresh(true), "sem cookies do navegador o arquivo novo é descartado");
        assertTrue(cookies.available(), "o arquivo anterior continua valendo");
        assertEquals(2, AutoCookies.countCookies(cookies.file()));
    }

    @Test
    void arquivoRecenteNaoReexporta() throws Exception {
        Path log = temp.resolve("ytdlp.log");
        Path fake = fakeYtDlp(log, temp.resolve("vazio"));
        AppSettings settings = new AppSettings();
        settings.ytDlpPath = fake.toString();
        YtDlp ytDlp = ytDlp(fake, settings);
        AutoCookies cookies = new AutoCookies(ytDlp, temp.resolve("dados"), () -> Optional.of("firefox"));
        cookies.ensureFresh();
        cookies.ensureFresh();
        cookies.ensureFresh();
        long exportacoes = Files.readAllLines(log).stream().filter(l -> l.contains("--cookies-from-browser")).count();
        assertEquals(1, exportacoes, "com o arquivo recente, o yt-dlp não é chamado de novo");
        // forçar reexporta
        assertTrue(cookies.refresh(true));
        exportacoes = Files.readAllLines(log).stream().filter(l -> l.contains("--cookies-from-browser")).count();
        assertEquals(2, exportacoes);
    }

    @Test
    void ytDlpUsaOArquivoAutomaticoQuandoNaoHaConfiguracao() throws Exception {
        Path fake = fakeYtDlp(temp.resolve("ytdlp.log"), temp.resolve("vazio"));
        AppSettings settings = new AppSettings();
        settings.ytDlpPath = fake.toString();
        YtDlp ytDlp = ytDlp(fake, settings);
        assertTrue(ytDlp.authOptions().isEmpty(), "sem arquivo ainda, nada é passado");

        Path file = ytDlp.cookies().file();
        Files.createDirectories(file.getParent());
        Files.writeString(file, "# Netscape HTTP Cookie File\n.youtube.com\tTRUE\t/\tTRUE\t0\tPREF\tf6=1\n");
        assertEquals(List.of("--cookies", file.toString()), ytDlp.authOptions());

        // configuração manual (legado) continua tendo prioridade
        settings.cookiesFromBrowser = "firefox";
        assertEquals(List.of("--cookies-from-browser", "firefox"), ytDlp.authOptions());
        assertTrue(ytDlp.autoCookieOptions().isEmpty(), "já configurado: não tenta o navegador padrão por cima");
    }

    @Test
    void autoCookieOptionsUsaOArquivoAutomaticoAntesDoNavegadorDireto() throws Exception {
        Path fake = fakeYtDlp(temp.resolve("ytdlp.log"), temp.resolve("vazio"));
        AppSettings settings = new AppSettings();
        settings.ytDlpPath = fake.toString();
        YtDlp ytDlp = ytDlp(fake, settings);
        Path file = ytDlp.cookies().file();
        Files.createDirectories(file.getParent());
        Files.writeString(file, "# Netscape HTTP Cookie File\n.youtube.com\tTRUE\t/\tTRUE\t0\tPREF\tf6=1\n");
        assertEquals(List.of("--cookies", file.toString()), ytDlp.autoCookieOptions(),
                "com verificação anti-bot, usa o arquivo automático (reexportado se estiver velho)");
        assertEquals(List.of("--cookies", file.toString()), ytDlp.refreshCookieOptions());
    }
}
