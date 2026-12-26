package br.com.palco.media;

import br.com.palco.core.AppPaths;
import br.com.palco.core.AppSettings;
import br.com.palco.core.ProcessRunner;
import br.com.palco.download.DownloadStore;
import br.com.palco.domain.Video;
import br.com.palco.ytdlp.YtDlp;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Um pedido descartado (o operador escolheu outro vídeo) precisa encerrar o
 * yt-dlp na hora, em vez de deixá-lo trabalhando até o tempo limite.
 */
class YtDlpStreamResolverCancelTest {

    @TempDir
    Path tempDir;

    @AfterEach
    void limparPropriedades() {
        System.clearProperty("palco.dataDir");
        System.clearProperty("palco.home");
    }

    @Test
    void pedidoDescartadoEncerraYtDlpNaHora() throws Exception {
        Assumptions.assumeFalse(
                System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"),
                "o yt-dlp falso é um script de shell");
        Path data = tempDir.resolve("dados");
        Path home = tempDir.resolve("app");
        System.setProperty("palco.dataDir", data.toString());
        System.setProperty("palco.home", home.toString());
        AppPaths paths = AppPaths.create();

        // yt-dlp de mentira: responde à sondagem de versão e, na resolução,
        // fica "pendurado" como se o YouTube estivesse demorando para responder.
        Path fake = tempDir.resolve("yt-dlp-falso");
        Files.writeString(fake, "#!/bin/sh\n"
                + "if [ \"$1\" = \"--version\" ]; then echo \"2026.12.12\"; exit 0; fi\n"
                + "sleep 30\n");
        fake.toFile().setExecutable(true);

        AppSettings settings = new AppSettings();
        settings.ytDlpPath = fake.toAbsolutePath().toString();
        YtDlp ytDlp = new YtDlp(paths, () -> settings);
        YtDlpStreamResolver resolver = new YtDlpStreamResolver(ytDlp,
                new DownloadStore(paths.downloadsIndex(), new ObjectMapper()), () -> settings);

        Video video = new Video("abc12345678", "Teste", "Canal", 60, 0L, "",
                "https://www.youtube.com/watch?v=abc12345678", false);
        AtomicBoolean cancelado = new AtomicBoolean(false);
        Thread gatilho = Thread.ofVirtual().start(() -> {
            try {
                Thread.sleep(500);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            cancelado.set(true);
        });

        long inicio = System.currentTimeMillis();
        assertThrows(ProcessRunner.CancelledException.class,
                () -> resolver.resolve(video, cancelado::get));
        long gasto = System.currentTimeMillis() - inicio;
        assertTrue(gasto < 6000, "o yt-dlp deveria ter sido encerrado na hora, levou " + gasto + " ms");
        gatilho.interrupt();
    }
}
