package br.com.palco.ytdlp;

import br.com.palco.core.AppPaths;
import br.com.palco.core.AppSettings;
import br.com.palco.core.ProcessResult;
import br.com.palco.core.ProcessRunner;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Localiza o yt-dlp (configuração, binário empacotado, PATH ou módulo Python)
 * e centraliza a execução com cookies opcionais.
 */
public final class YtDlp {
    private final AppPaths paths;
    private final Supplier<AppSettings> settings;
    private final ProcessRunner runner = new ProcessRunner();

    private volatile List<String> prefix;
    private volatile String version = "";
    private volatile String description = "não localizado";
    private volatile boolean probed;

    public YtDlp(AppPaths paths, Supplier<AppSettings> settings) {
        this.paths = paths;
        this.settings = settings;
    }

    public synchronized void probe() {
        probed = false;
        commandPrefix();
    }

    public synchronized List<String> commandPrefix() {
        if (probed && prefix != null) {
            return prefix;
        }
        probed = true;
        for (List<String> candidate : candidates()) {
            try {
                List<String> cmd = new ArrayList<>(candidate);
                cmd.add("--version");
                ProcessResult result = runner.run(cmd, Duration.ofSeconds(8));
                if (result.ok() && !result.stdout().isBlank()) {
                    prefix = List.copyOf(candidate);
                    version = result.stdout().trim().lines().findFirst().orElse("");
                    description = String.join(" ", candidate) + " (v" + version + ")";
                    return prefix;
                }
            } catch (IOException | InterruptedException e) {
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        prefix = null;
        description = "não localizado";
        throw new YtDlpUnavailableException(
                "yt-dlp não foi encontrado. Instale o yt-dlp ou informe o caminho em Administração → Avançado.");
    }

    private List<List<String>> candidates() {
        Set<List<String>> list = new LinkedHashSet<>();
        AppSettings s = settings.get();
        String configured = s == null ? "" : s.ytDlpPath;
        if (configured != null && !configured.isBlank()) {
            list.add(List.of(configured.trim()));
        }
        String env = System.getenv("PALCO_YTDLP");
        if (env != null && !env.isBlank()) {
            list.add(List.of(env.trim()));
        }
        boolean windows = isWindows();
        String binary = windows ? "yt-dlp.exe" : "yt-dlp";
        addIfPresent(list, paths.appHome().resolve("bin").resolve(binary));
        addIfPresent(list, paths.appHome().resolve("tools").resolve(binary));
        addIfPresent(list, paths.appHome().resolve(binary));
        list.add(List.of("yt-dlp"));
        if (!windows) {
            list.add(List.of("python3", "-m", "yt_dlp"));
        }
        list.add(List.of("python", "-m", "yt_dlp"));
        return new ArrayList<>(list);
    }

    private static void addIfPresent(Set<List<String>> list, Path path) {
        if (Files.isRegularFile(path)) {
            list.add(List.of(path.toAbsolutePath().toString()));
        }
    }

    public List<String> authOptions() {
        List<String> options = new ArrayList<>();
        AppSettings s = settings.get();
        if (s == null) {
            return options;
        }
        if (s.cookiesFile != null && !s.cookiesFile.isBlank()) {
            Path cookiePath = Path.of(s.cookiesFile.trim());
            if (Files.isRegularFile(cookiePath)) {
                options.add("--cookies");
                options.add(cookiePath.toAbsolutePath().toString());
            }
        } else if (s.cookiesFromBrowser != null && !s.cookiesFromBrowser.isBlank()) {
            options.add("--cookies-from-browser");
            options.add(s.cookiesFromBrowser.trim());
        }
        return options;
    }

    /**
     * Cookies do navegador padrão do computador. Só é usado quando o YouTube pede
     * verificação anti-bot e o operador não configurou cookies próprios.
     */
    public List<String> autoCookieOptions() {
        if (!authOptions().isEmpty()) {
            return List.of();
        }
        return DefaultBrowser.detect()
                .map(browser -> List.of("--cookies-from-browser", browser))
                .orElse(List.of());
    }

    /** Texto de erro do yt-dlp que indica verificação anti-bot / login exigido pelo YouTube. */
    public static boolean isBotCheck(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        String lower = text.toLowerCase(Locale.ROOT);
        return lower.contains("sign in to confirm") || lower.contains("not a bot")
                || lower.contains("confirm you’re not a bot") || lower.contains("confirm you're not a bot")
                || lower.contains("please sign in") || lower.contains("login required");
    }

    public ProcessResult run(List<String> args, Duration timeout) {
        return run(args, timeout, () -> false);
    }

    /**
     * Executa o yt-dlp com possibilidade de cancelar: quando {@code cancelled}
     * devolver {@code true} (o operador pediu outro vídeo), o processo é
     * encerrado e {@link ProcessRunner.CancelledException} é lançada — quem
     * chamou sabe que o pedido foi descartado, não que houve falha.
     */
    public ProcessResult run(List<String> args, Duration timeout, java.util.function.BooleanSupplier cancelled) {
        List<String> cmd = new ArrayList<>(commandPrefix());
        cmd.addAll(args);
        try {
            return runner.run(cmd, timeout, cancelled);
        } catch (ProcessRunner.CancelledException e) {
            throw e;
        } catch (IOException e) {
            throw new YtDlpUnavailableException("Não foi possível executar o yt-dlp: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new YtDlpUnavailableException("Execução do yt-dlp interrompida.", e);
        }
    }

    public boolean isAvailable() {
        try {
            commandPrefix();
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    public String version() {
        return version;
    }

    public String description() {
        return description;
    }

    public String resolvedPath() {
        List<String> p = prefix;
        return p == null ? "" : String.join(" ", p);
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    /**
     * Traduz erros comuns do yt-dlp para mensagens acionáveis em português.
     */
    public static String friendlyError(String raw) {
        String text = raw == null ? "" : raw.trim();
        String lower = text.toLowerCase(Locale.ROOT);
        if (lower.contains("sign in to confirm") || lower.contains("not a bot") || lower.contains("confirm you’re not a bot")) {
            return "O YouTube pediu uma verificação anti-bot. O Palco já tentou usar os cookies do navegador padrão; "
                    + "entre no YouTube por esse navegador e tente de novo, ou configure “Cookies do navegador” "
                    + "(ex.: chrome ou firefox) / um arquivo cookies.txt em Administração → Avançado.";
        }
        if (lower.contains("this live stream recording is not available")) {
            return "Esta transmissão ao vivo não está mais disponível.";
        }
        if (lower.contains("private video")) {
            return "Este vídeo é privado.";
        }
        if (lower.contains("video unavailable")) {
            return "Este vídeo está indisponível.";
        }
        if (lower.contains("members-only") || lower.contains("join this channel")) {
            return "Este vídeo é exclusivo para membros do canal.";
        }
        if (lower.contains("age-restricted") || lower.contains("confirm your age")) {
            return "Este vídeo tem restrição de idade e exige cookies de uma conta autenticada.";
        }
        if (lower.contains("timed out") || lower.contains("timeout")) {
            return "A operação com o YouTube excedeu o tempo limite. Verifique a conexão e tente novamente.";
        }
        if (lower.contains("no such file") || lower.contains("not found") || lower.contains("not recognized")) {
            return "yt-dlp não foi encontrado. Instale-o ou configure o caminho em Administração → Avançado.";
        }
        if (lower.contains("unable to download webpage") || lower.contains("failed to resolve")) {
            return "Não foi possível acessar o YouTube. Verifique a conexão e tente novamente.";
        }
        String last = "";
        for (String line : text.split("\\R")) {
            if (!line.isBlank()) {
                last = line.trim();
            }
        }
        if (last.startsWith("ERROR:")) {
            last = last.substring(6).trim();
        }
        if (last.length() > 240) {
            last = last.substring(0, 240) + "…";
        }
        return last.isBlank() ? "Falha ao consultar o YouTube." : last;
    }
}
