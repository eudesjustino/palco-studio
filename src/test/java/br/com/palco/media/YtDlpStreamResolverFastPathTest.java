package br.com.palco.media;

import br.com.palco.core.AppPaths;
import br.com.palco.core.AppSettings;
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
import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Caminho rápido da resolução do link: o yt-dlp é chamado sem a página do
 * vídeo ({@code youtube:player_skip=webpage,configs}), o que mede ~1,8 s em
 * vez de ~3,7 s com o yt-dlp real. Se esse caminho não devolver formatos, o
 * resolvedor repete do jeito completo; plano com cliente do YouTube não usa o
 * caminho rápido.
 */
class YtDlpStreamResolverFastPathTest {

    private static final String FORMATOS = "echo \"PALCOURL NA\"\n"
            + "echo \"PALCOHDR NA\"\n"
            + "echo 'PALCOFMTS [{\"format_id\": \"137\", \"url\": \"https://rr1.googlevideo.com/v?clen=500\", "
            + "\"http_headers\": {\"User-Agent\": \"TV/1\"}}, {\"format_id\": \"140\", "
            + "\"url\": \"https://rr1.googlevideo.com/a?clen=50\", \"http_headers\": {\"User-Agent\": \"TV/1\"}}]'\n";

    @TempDir
    Path tempDir;

    @AfterEach
    void limparPropriedades() {
        System.clearProperty("palco.dataDir");
        System.clearProperty("palco.home");
    }

    private YtDlpStreamResolver resolvedor(Path argsLog, boolean rapidoFalha) throws Exception {
        Assumptions.assumeFalse(
                System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"),
                "o yt-dlp falso é um script de shell");
        Path data = tempDir.resolve("dados");
        Path home = tempDir.resolve("app");
        System.setProperty("palco.dataDir", data.toString());
        System.setProperty("palco.home", home.toString());
        AppPaths paths = AppPaths.create();

        String script = "#!/bin/sh\n"
                + "if [ \"$1\" = \"--version\" ]; then echo \"2026.12.12\"; exit 0; fi\n"
                + "printf '%s\\n' \"$*\" >> '" + argsLog.toAbsolutePath() + "'\n";
        if (rapidoFalha) {
            script += "case \"$*\" in\n"
                    + "  *\"player_skip=webpage,configs\"*) "
                    + "echo \"ERROR: Requested format is not available. Use --list-formats for a list of available formats\" >&2; exit 1;;\n"
                    + "esac\n";
        }
        script += FORMATOS;
        Path fake = tempDir.resolve("yt-dlp-falso");
        Files.writeString(fake, script);
        fake.toFile().setExecutable(true);

        AppSettings settings = new AppSettings();
        settings.ytDlpPath = fake.toAbsolutePath().toString();
        YtDlp ytDlp = new YtDlp(paths, () -> settings);
        return new YtDlpStreamResolver(ytDlp,
                new DownloadStore(paths.downloadsIndex(), new ObjectMapper()), () -> settings);
    }

    private static Video video() {
        return new Video("abc12345678", "Teste", "Canal", 60, 0L, "",
                "https://www.youtube.com/watch?v=abc12345678", false);
    }

    private static List<String> linhas(Path argsLog) throws Exception {
        // As sondagens de versão/ajuda (--version, --help) não são resoluções.
        return Files.exists(argsLog)
                ? Files.readAllLines(argsLog).stream()
                        .filter(l -> !l.startsWith("--help") && !l.startsWith("--version"))
                        .toList()
                : List.of();
    }

    @Test
    void caminhoRapidoPedeAoYtDlpParaPularAPaginaDoVideo() throws Exception {
        assertEquals("youtube:player_skip=webpage,configs", YtDlpStreamResolver.FAST_PLAYER_SKIP);
        Path argsLog = tempDir.resolve("args.log");
        YtDlpStreamResolver resolver = resolvedor(argsLog, false);

        ResolvedStream stream = resolver.resolve(video(), () -> false);

        assertTrue(stream.mediaUrl().startsWith("https://rr1.googlevideo.com/v"), stream.mediaUrl());
        assertTrue(stream.audioUrl() != null && stream.audioUrl().startsWith("https://rr1.googlevideo.com/a"));
        List<String> chamadas = linhas(argsLog);
        assertFalse(chamadas.isEmpty(), "o yt-dlp falso deveria ter sido chamado");
        for (String linha : chamadas) {
            assertTrue(linha.contains("--extractor-args youtube:player_skip=webpage,configs"),
                    "toda chamada do plano padrão usa o caminho rápido: " + linha);
            assertFalse(linha.contains("player_client="), "sem trocar de cliente: " + linha);
        }
    }

    @Test
    void quandoOCaminhoRapidoNaoDevolveFormatosRepeteDoJeitoCompleto() throws Exception {
        Path argsLog = tempDir.resolve("args.log");
        YtDlpStreamResolver resolver = resolvedor(argsLog, true);

        ResolvedStream stream = resolver.resolve(video(), () -> false);

        assertTrue(stream.mediaUrl().startsWith("https://rr1.googlevideo.com/v"), stream.mediaUrl());
        List<String> chamadas = linhas(argsLog);
        long rapidas = chamadas.stream().filter(l -> l.contains("player_skip=webpage,configs")).count();
        long completas = chamadas.stream().filter(l -> !l.contains("player_skip=webpage,configs")).count();
        assertTrue(rapidas >= 1, "tentou primeiro o caminho rápido: " + chamadas);
        assertTrue(completas >= 1, "e repetiu sem o player_skip: " + chamadas);
        for (String linha : chamadas) {
            if (!linha.contains("player_skip=webpage,configs")) {
                assertFalse(linha.contains("--extractor-args"), "o caminho completo não força extractor-args: " + linha);
            }
        }
    }

    @Test
    void planoComClienteDoYoutubeNaoUsaOCaminhoRapido() throws Exception {
        Path argsLog = tempDir.resolve("args.log");
        YtDlpStreamResolver resolver = resolvedor(argsLog, false);

        ResolvedStream stream = resolver.resolveQuality(video(), 1080, () -> false,
                AccessPlan.client("default,-tv_samsung"));

        assertTrue(stream.mediaUrl().startsWith("https://rr1.googlevideo.com/v"), stream.mediaUrl());
        List<String> chamadas = linhas(argsLog);
        assertFalse(chamadas.isEmpty());
        for (String linha : chamadas) {
            assertTrue(linha.contains("youtube:player_client=default,-tv_samsung"),
                    "o plano com cliente manda o player_client: " + linha);
            assertFalse(linha.contains("player_skip"), "e não tenta o caminho rápido: " + linha);
        }
    }
}
