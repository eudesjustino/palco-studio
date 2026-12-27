package br.com.palco.ytdlp;

import br.com.palco.core.AppPaths;
import br.com.palco.core.Diag;
import br.com.palco.core.ProcessResult;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Arquivo de cookies próprio do Palco, mantido automaticamente.
 *
 * <p>O operador não configura nada: o Palco usa o navegador padrão do
 * computador (onde ele já está conectado ao YouTube) para exportar os cookies
 * para {@code <pasta de dados>/cookies.txt} (formato Netscape) e passa esse
 * arquivo ao yt-dlp em todas as chamadas ({@code --cookies}). O arquivo é
 * renovado sozinho quando fica velho ({@link #TTL_MS}) e sempre que o servidor
 * de vídeo recusa um link (HTTP 403/410) — ver {@code AccessPlan.cookies()}.</p>
 *
 * <p>A exportação é feita pelo próprio yt-dlp, sem internet e sem extrair
 * nenhum vídeo: {@code yt-dlp --cookies-from-browser <navegador> --cookies
 * <arquivo novo> --load-info-json <info mínima> --skip-download}. O yt-dlp lê
 * os cookies do navegador, junta com o arquivo indicado em {@code --cookies} e
 * grava o resultado ao terminar. Só o arquivo novo é substituído quando ele
 * tem ao menos um cookie: se o navegador não tiver cookies (ou não existir),
 * o arquivo anterior continua valendo e o app segue sem cookies.</p>
 */
public final class AutoCookies {
    /** Idade a partir da qual o arquivo é reexportado do navegador. */
    static final long TTL_MS = Duration.ofMinutes(20).toMillis();
    /** Tempo máximo da exportação (o yt-dlp só lê o banco do navegador). */
    static final Duration EXPORT_TIMEOUT = Duration.ofSeconds(30);
    /** Info mínima para o yt-dlp processar e sair sem baixar nada (não acessa a internet). */
    static final String SEED_JSON = "{\"id\":\"palco-cookies\",\"title\":\"Palco Studio\","
            + "\"formats\":[{\"format_id\":\"cookies\",\"url\":\"https://www.youtube.com/\",\"ext\":\"mp4\","
            + "\"protocol\":\"https\"}]}";

    private final YtDlp ytDlp;
    private final Path file;
    private final Path seedFile;
    private final Supplier<Optional<String>> browser;
    private final Object lock = new Object();
    private volatile long lastExportAt;
    private volatile String lastBrowser = "";
    private volatile boolean warnedNoBrowser;

    public AutoCookies(YtDlp ytDlp, AppPaths paths) {
        this(ytDlp, paths.dataDir(), DefaultBrowser::detect);
    }

    AutoCookies(YtDlp ytDlp, Path dataDir, Supplier<Optional<String>> browser) {
        this.ytDlp = ytDlp;
        this.file = dataDir.resolve("cookies.txt").toAbsolutePath();
        this.seedFile = dataDir.resolve("cookies-seed.json").toAbsolutePath();
        this.browser = browser == null ? Optional::empty : browser;
    }

    /** Caminho do arquivo de cookies do Palco ({@code <pasta de dados>/cookies.txt}). */
    public Path file() {
        return file;
    }

    /** O arquivo existe e tem pelo menos um cookie? */
    public boolean available() {
        return countCookies(file) > 0;
    }

    /** O arquivo foi exportado há menos de {@link #TTL_MS}? */
    public boolean fresh() {
        if (!Files.isRegularFile(file)) {
            return false;
        }
        if (lastExportAt > 0 && System.currentTimeMillis() - lastExportAt < TTL_MS) {
            return true;
        }
        try {
            return System.currentTimeMillis() - Files.getLastModifiedTime(file).toMillis() < TTL_MS;
        } catch (IOException e) {
            return false;
        }
    }

    /** Argumentos do yt-dlp com o arquivo de cookies automático (vazio se ainda não existe). */
    public List<String> options() {
        return available() ? List.of("--cookies", file.toString()) : List.of();
    }

    /** Garante que o arquivo existe e está recente; exporta do navegador se preciso. */
    public void ensureFresh() {
        if (fresh()) {
            return;
        }
        refresh(false);
    }

    /**
     * Exporta os cookies do navegador padrão para {@link #file()}.
     *
     * @param force {@code true} ignora a validade do arquivo (usado quando o servidor recusa um link)
     * @return {@code true} se o arquivo foi atualizado com cookies do navegador
     */
    public boolean refresh(boolean force) {
        synchronized (lock) {
            if (!force && fresh() && available()) {
                return true;
            }
            Optional<String> detected = browser.get();
            if (detected.isEmpty()) {
                if (!warnedNoBrowser) {
                    warnedNoBrowser = true;
                    Diag.log("ytdlp", "Cookies automáticos: nenhum navegador padrão detectado — seguindo sem o arquivo de cookies");
                }
                return false;
            }
            String name = detected.get();
            Path tmp = file.resolveSibling("cookies.new.txt");
            try {
                Files.createDirectories(file.getParent());
                Files.deleteIfExists(tmp);
                Files.writeString(seedFile, SEED_JSON, StandardCharsets.UTF_8);
            } catch (IOException e) {
                Diag.log("ytdlp", "Cookies automáticos: não foi possível preparar a exportação (" + e.getMessage() + ")");
                return false;
            }
            List<String> args = List.of("--cookies-from-browser", name, "--cookies", tmp.toString(),
                    "--load-info-json", seedFile.toString(), "--skip-download", "--no-warnings", "--no-playlist");
            try {
                ProcessResult result = ytDlp.run(args, EXPORT_TIMEOUT);
                if (!result.ok()) {
                    String raw = result.stderr().isBlank() ? result.stdout() : result.stderr();
                    Diag.log("ytdlp", "Cookies automáticos: o yt-dlp não conseguiu ler os cookies do " + name
                            + " (" + YtDlp.friendlyError(raw) + ")");
                }
            } catch (RuntimeException e) {
                Diag.log("ytdlp", "Cookies automáticos: falha ao exportar do " + name + " (" + e.getMessage() + ")");
            }
            int n = countCookies(tmp);
            if (n <= 0) {
                deleteQuietly(tmp);
                Diag.log("ytdlp", "Cookies automáticos: o navegador " + name
                        + " não devolveu cookies do YouTube (arquivo anterior mantido)");
                return false;
            }
            try {
                try {
                    Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (IOException atomicFailed) {
                    Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
                }
            } catch (IOException e) {
                deleteQuietly(tmp);
                Diag.log("ytdlp", "Cookies automáticos: não foi possível salvar " + file + " (" + e.getMessage() + ")");
                return false;
            }
            lastExportAt = System.currentTimeMillis();
            lastBrowser = name;
            Diag.log("ytdlp", "Cookies automáticos: " + n + (n == 1 ? " cookie" : " cookies") + " do " + name
                    + " salvos em " + file);
            return true;
        }
    }

    /** Último navegador usado na exportação (texto vazio se nenhuma aconteceu). */
    public String lastBrowser() {
        return lastBrowser;
    }

    private static void deleteQuietly(Path p) {
        try {
            Files.deleteIfExists(p);
        } catch (IOException ignored) {
        }
    }

    /** Conta os cookies (linhas no formato Netscape, com tabulação) de um arquivo de cookies. */
    static int countCookies(Path p) {
        if (p == null || !Files.isRegularFile(p)) {
            return 0;
        }
        int n = 0;
        try {
            for (String line : Files.readAllLines(p, StandardCharsets.UTF_8)) {
                if (line == null) {
                    continue;
                }
                String t = line.trim();
                if (t.isEmpty() || t.startsWith("#")) {
                    continue;
                }
                if (t.indexOf('\t') > 0) {
                    n++;
                }
            }
        } catch (IOException e) {
            return 0;
        }
        return n;
    }
}
