package br.com.palco.ytdlp;

import br.com.palco.core.AppPaths;
import br.com.palco.core.Diag;
import br.com.palco.core.Net;
import br.com.palco.core.AppSettings;
import br.com.palco.core.ProcessResult;
import br.com.palco.core.ProcessRunner;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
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
    private final AutoCookies cookies;

    private volatile List<String> prefix;
    private volatile String version = "";
    private volatile String description = "não localizado";
    private volatile boolean probed;

    public YtDlp(AppPaths paths, Supplier<AppSettings> settings) {
        this.paths = paths;
        this.settings = settings;
        this.cookies = new AutoCookies(this, paths);
    }

    /** Arquivo de cookies automático do Palco (exportado do navegador padrão, sem configuração). */
    public AutoCookies cookies() {
        return cookies;
    }

    /** Reexporta os cookies do navegador padrão agora (usado quando o servidor recusa um link). */
    public boolean refreshCookies() {
        return cookies.refresh(true);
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
                    startJsRuntimeDetection();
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
        List<String> legacy = legacyCookieOptions();
        if (!legacy.isEmpty()) {
            return legacy;
        }
        // Nada configurado à mão: usa o arquivo de cookies automático do Palco
        // (exportado do navegador padrão, mantido em <pasta de dados>/cookies.txt).
        return cookies.options();
    }

    /**
     * Cookies configurados à mão (legado: arquivo próprio ou navegador informado
     * nas configurações). Vazio = usar o modo automático do Palco.
     */
    private List<String> legacyCookieOptions() {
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
     * Runtime de JavaScript para o yt-dlp (deno, node, quickjs ou bun). O YouTube
     * passou a exigir um runtime de JS para extrair todos os formatos; sem ele,
     * alguns vídeos ficam sem nenhum formato de vídeo ("Requested format is not
     * available"). O pacote traz o QuickJS (bin/qjs), pequeno e sem instalação;
     * deno, node e bun instalados na máquina também são aproveitados. Só entram
     * os runtimes que existem e somente se o yt-dlp conhecer {@code --js-runtimes}.
     */
    public List<String> jsRuntimeOptions() {
        List<String> cached = jsRuntimes;
        if (cached != null) {
            return cached;
        }
        startJsRuntimeDetection();
        return List.of();
    }

    /**
     * Descobre os runtimes em segundo plano: nenhuma chamada ao yt-dlp espera
     * por esta detecção (a resolução do primeiro vídeo não pode atrasar).
     */
    public void startJsRuntimeDetection() {
        if (!jsRuntimeDetectionStarted.compareAndSet(false, true)) {
            return;
        }
        Thread.ofVirtual().name("palco-ytdlp-js").start(() -> {
            List<String> options = new ArrayList<>();
            try {
                if (supportsJsRuntimes()) {
                    for (String runtime : List.of("deno", "node", "quickjs", "bun")) {
                        String found = findRuntime(runtime);
                        if (found != null) {
                            options.add("--js-runtimes");
                            options.add(found.equals(runtime) ? runtime : runtime + ":" + found);
                        }
                    }
                    if (options.isEmpty()) {
                        // Nenhum runtime instalado: baixa o QuickJS para bin/ (uma vez).
                        String installed = provisionQuickJs();
                        if (installed != null) {
                            options.add("--js-runtimes");
                            options.add("quickjs:" + installed);
                        }
                    }
                }
            } catch (RuntimeException ignored) {
            }
            if (!options.isEmpty()) {
                Diag.log("ytdlp", "Runtime de JavaScript para o YouTube: "
                        + String.join(" ", options).replace("--js-runtimes ", "").trim());
            } else {
                Diag.log("ytdlp", "Nenhum runtime de JavaScript disponível para o YouTube: "
                        + "o yt-dlp vai rodar sem --js-runtimes (alguns vídeos podem ficar sem formatos)");
            }
            jsRuntimes = List.copyOf(options);
        });
    }

    private volatile List<String> jsRuntimes;
    private volatile Boolean jsRuntimesSupported;
    private final java.util.concurrent.atomic.AtomicBoolean jsRuntimeDetectionStarted =
            new java.util.concurrent.atomic.AtomicBoolean();

    /** A detecção dos runtimes de JavaScript já terminou (com ou sem runtime encontrado)? */
    public boolean jsRuntimeReady() {
        return jsRuntimes != null;
    }

    /**
     * Texto curto dos runtimes de JavaScript que vão junto com a chamada ao
     * yt-dlp, para o log: {@code "node (/usr/bin/node), quickjs (/opt/palco/bin/qjs)"}.
     */
    static String describeJsRuntimes(List<String> jsOptions) {
        if (jsOptions == null || jsOptions.isEmpty()) {
            return "";
        }
        List<String> names = new ArrayList<>();
        for (int i = 0; i < jsOptions.size(); i++) {
            String option = jsOptions.get(i);
            if ("--js-runtimes".equals(option)) {
                if (i + 1 < jsOptions.size()) {
                    names.add(jsOptions.get(++i));
                }
            } else if (option != null && !option.isBlank()) {
                names.add(option);
            }
        }
        return String.join(", ", names);
    }

    /** Argumentos do yt-dlp para o log: sem os parâmetros das URLs e em tamanho curto. */
    static String summarizeArgs(List<String> args) {
        if (args == null || args.isEmpty()) {
            return "";
        }
        List<String> parts = new ArrayList<>();
        for (String arg : args) {
            if (arg != null && (arg.startsWith("http://") || arg.startsWith("https://"))) {
                parts.add(Diag.shortUrl(arg));
            } else {
                parts.add(arg == null ? "" : arg);
            }
        }
        String text = String.join(" ", parts).replaceAll("\\s+", " ").trim();
        return text.length() > 200 ? text.substring(0, 200) + "…" : text;
    }

    private boolean supportsJsRuntimes() {
        Boolean cached = jsRuntimesSupported;
        if (cached != null) {
            return cached;
        }
        boolean supported = false;
        try {
            ProcessResult help = runner.run(List.of(commandPrefix().get(0), "--help"), Duration.ofSeconds(8));
            String text = (help.stdout() == null ? "" : help.stdout()) + (help.stderr() == null ? "" : help.stderr());
            supported = text.contains("--js-runtimes");
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
        }
        jsRuntimesSupported = supported;
        return supported;
    }

    /** Caminho (ou nome no PATH) do runtime, ou null se não estiver instalado. */
    private String findRuntime(String runtime) {
        for (String candidate : runtimeCandidates(runtime)) {
            try {
                ProcessResult result = runner.run(List.of(candidate, "--version"), Duration.ofSeconds(5));
                if (result.ok()) {
                    return candidate.equals(runtime) ? runtime : candidate;
                }
            } catch (IOException | InterruptedException e) {
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        return null;
    }

    private List<String> runtimeCandidates(String runtime) {
        List<String> list = new ArrayList<>();
        if (!"quickjs".equals(runtime)) {
            list.add(runtime);
        }
        // Runtime empacotado com o aplicativo (Palco Studio\bin\qjs[.exe]) ou
        // baixado pelo próprio app na pasta de dados.
        String bundled = "quickjs".equals(runtime) ? (isWindows() ? "qjs.exe" : "qjs") : null;
        if (bundled != null) {
            for (String dir : List.of("bin", "tools", "")) {
                Path candidate = dir.isEmpty() ? paths.appHome().resolve(bundled)
                        : paths.appHome().resolve(dir).resolve(bundled);
                if (Files.isRegularFile(candidate)) {
                    list.add(candidate.toAbsolutePath().toString());
                }
            }
            Path inData = paths.dataDir().resolve("bin").resolve(bundled);
            if (Files.isRegularFile(inData)) {
                list.add(inData.toAbsolutePath().toString());
            }
        }
        if (isWindows()) {
            String local = System.getenv("LOCALAPPDATA");
            String profile = System.getenv("USERPROFILE");
            String programFiles = System.getenv("ProgramFiles");
            if ("node".equals(runtime)) {
                if (programFiles != null) {
                    list.add(programFiles + "\\nodejs\\node.exe");
                }
                if (local != null) {
                    list.add(local + "\\Programs\\nodejs\\node.exe");
                }
            } else if ("deno".equals(runtime) && profile != null) {
                list.add(profile + "\\.deno\\bin\\deno.exe");
            } else if ("quickjs".equals(runtime)) {
                if (programFiles != null) {
                    list.add(programFiles + "\\qjs\\qjs.exe");
                }
                if (profile != null) {
                    list.add(profile + "\\.qjs\\qjs.exe");
                }
            } else if ("bun".equals(runtime) && profile != null) {
                list.add(profile + "\\.bun\\bin\\bun.exe");
            }
        } else {
            if ("node".equals(runtime)) {
                list.add("/usr/local/bin/node");
                list.add("/usr/bin/node");
            } else if ("deno".equals(runtime)) {
                list.add("/usr/local/bin/deno");
                list.add("/usr/bin/deno");
            } else if ("quickjs".equals(runtime)) {
                list.add("/usr/local/bin/qjs");
                list.add("/usr/bin/qjs");
            } else if ("bun".equals(runtime)) {
                list.add("/usr/local/bin/bun");
                list.add("/usr/bin/bun");
            }
        }
        return list;
    }

    /** Versão do QuickJS (quickjs-ng) usada quando não há runtime de JavaScript instalado. */
    static final String QUICKJS_VERSION = "v0.19.0";
    static final String QUICKJS_DOWNLOAD = "https://github.com/quickjs-ng/quickjs/releases/download/";
    static final String QUICKJS_BASE = QUICKJS_DOWNLOAD + QUICKJS_VERSION + "/";

    /** Versão do QuickJS (quickjs-ng) que vem embutida no aplicativo (ex.: {@code v0.19.0}). */
    public static String bundledQuickJsVersion() {
        return QUICKJS_VERSION;
    }

    /** Nome do arquivo do QuickJS para o sistema operacional e a arquitetura dados. */
    public static String quickJsAsset(String osName, String osArch) {
        String os = osName == null ? "" : osName.toLowerCase(Locale.ROOT);
        String arch = osArch == null ? "" : osArch.toLowerCase(Locale.ROOT);
        boolean arm = arch.contains("aarch64") || arch.contains("arm64");
        boolean x86 = arch.contains("x86_64") || arch.contains("amd64") || arch.contains("x64");
        if (os.contains("win")) {
            return x86 ? "qjs-windows-x86_64.exe" : null;
        }
        if (os.contains("mac") || os.contains("darwin")) {
            return arm ? "qjs-darwin-arm64" : (x86 ? "qjs-darwin-x86_64" : null);
        }
        if (os.contains("linux")) {
            return arm ? "qjs-linux-aarch64" : (x86 ? "qjs-linux-x86_64" : null);
        }
        return null;
    }

    /**
     * Instala o QuickJS (quickjs-ng, ~2 MB) em {@code <pasta do app>/bin/qjs[.exe]}
     * (ou na pasta de dados, se a do app não for gravável) quando não há runtime de
     * JavaScript instalado. O YouTube exige um runtime de JS para liberar todos os
     * formatos de vídeo; sem ele o yt-dlp só devolve storyboards e o erro é
     * "Requested format is not available".
     *
     * <p>O binário já vem embutido no aplicativo ({@code /qjs/<asset>} no jar) para
     * Windows x64, Linux x64 e Linux arm64, então a instalação é feita sem internet.
     * Se o recurso não existir para esta plataforma (macOS, por exemplo) ou não
     * executar, o app baixa o mesmo arquivo do GitHub.</p>
     */
    private String provisionQuickJs() {
        String asset = quickJsAsset(System.getProperty("os.name"), System.getProperty("os.arch"));
        if (asset == null) {
            return null;
        }
        Path dir = quickJsDir();
        if (dir == null) {
            return null;
        }
        String name = isWindows() ? "qjs.exe" : "qjs";
        Path target = dir.resolve(name);
        Path tmp = dir.resolve(name + ".new");
        String bundled = extractBundledQuickJs(asset, target, tmp);
        if (bundled != null) {
            return bundled;
        }
        try {
            return downloadQuickJs(QUICKJS_VERSION, asset, target, tmp, null);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            Diag.log("ytdlp", "QuickJS: download interrompido");
            return null;
        } catch (IOException | RuntimeException e) {
            Diag.log("ytdlp", "QuickJS: não foi possível baixar (" + e + ")");
            return null;
        }
    }

    /**
     * Pasta gravável onde o QuickJS é instalado: {@code <pasta do app>/bin} ou, se
     * não for gravável, {@code <pasta de dados>/bin}. {@code null} se nenhuma servir.
     */
    private Path quickJsDir() {
        Path dir = paths.appHome().resolve("bin");
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            dir = paths.dataDir().resolve("bin");
        }
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            return null;
        }
        if (!Files.isWritable(dir)) {
            dir = paths.dataDir().resolve("bin");
            try {
                Files.createDirectories(dir);
            } catch (IOException e) {
                return null;
            }
            if (!Files.isWritable(dir)) {
                return null;
            }
        }
        return dir;
    }

    /**
     * Extrai o QuickJS que já vem embutido no aplicativo ({@code /qjs/<asset>} no jar)
     * para {@code bin/qjs[.exe]}, sem precisar de internet. Devolve o caminho instalado
     * ou {@code null} se não houver recurso para esta plataforma ou se ele não
     * executar (nesse caso o chamador baixa do GitHub).
     */
    public Path installBundledQuickJs() {
        String asset = quickJsAsset(System.getProperty("os.name"), System.getProperty("os.arch"));
        if (asset == null) {
            return null;
        }
        Path dir = quickJsDir();
        if (dir == null) {
            return null;
        }
        String name = isWindows() ? "qjs.exe" : "qjs";
        String installed = extractBundledQuickJs(asset, dir.resolve(name), dir.resolve(name + ".new"));
        if (installed == null) {
            return null;
        }
        refreshJsRuntimes();
        return Path.of(installed);
    }

    /**
     * Baixa e instala o QuickJS da tag indicada (ex.: {@code v0.19.0}) do quickjs-ng,
     * com novas tentativas automáticas, validando o executável antes de substituir o
     * atual. Devolve o caminho instalado.
     */
    public Path installQuickJs(String tag) throws IOException, InterruptedException {
        String asset = quickJsAsset(System.getProperty("os.name"), System.getProperty("os.arch"));
        if (asset == null) {
            throw new IOException("Não há QuickJS para este sistema (" + System.getProperty("os.name") + " "
                    + System.getProperty("os.arch") + ").");
        }
        Path dir = quickJsDir();
        if (dir == null) {
            throw new IOException("Sem permissão para gravar o QuickJS em " + paths.appHome().resolve("bin") + ".");
        }
        String name = isWindows() ? "qjs.exe" : "qjs";
        Path target = dir.resolve(name);
        Path tmp = dir.resolve(name + ".new");
        String installed = downloadQuickJs(tag, asset, target, tmp, null);
        refreshJsRuntimes();
        return Path.of(installed);
    }

    /**
     * Baixa o QuickJS da tag indicada (ex.: {@code v0.19.0}) do quickjs-ng e instala em
     * {@code target}. Cada tentativa apaga o arquivo parcial e baixa de novo; só depois
     * de esgotar as tentativas a falha é lançada.
     */
    private String downloadQuickJs(String version, String asset, Path target, Path tmp, java.util.function.Consumer<String> onRetry)
            throws IOException, InterruptedException {
        Diag.log("ytdlp", "Baixando QuickJS " + version + " (" + asset + ") para " + target);
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(15))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
        HttpRequest request = HttpRequest.newBuilder(URI.create(QUICKJS_DOWNLOAD + version + "/" + asset))
                .timeout(Duration.ofMinutes(2))
                .header("User-Agent", "PalcoStudio")
                .GET()
                .build();
        String installed;
        try {
            installed = Net.retry("baixar QuickJS " + version + " (" + asset + ")", onRetry, () -> {
                Files.deleteIfExists(tmp);
                HttpResponse<Path> response = client.send(request, HttpResponse.BodyHandlers.ofFile(tmp));
                int code = response.statusCode();
                if (code != 200) {
                    Files.deleteIfExists(tmp);
                    Diag.log("ytdlp", "QuickJS: o GitHub respondeu " + code + " ao baixar " + asset);
                    if (Net.isTransient(code)) {
                        throw new IOException("o GitHub respondeu HTTP " + code);
                    }
                    throw new Net.PermanentException("O GitHub respondeu " + code + " ao baixar o QuickJS " + version + ".");
                }
                long size = Files.size(tmp);
                if (size < 200_000) {
                    Files.deleteIfExists(tmp);
                    Diag.log("ytdlp", "QuickJS: o arquivo baixado parece incompleto (" + size + " bytes)");
                    throw new IOException("o arquivo do QuickJS chegou incompleto (" + size + " bytes)");
                }
                String result = finishQuickJs(tmp, target, "baixado");
                if (result == null) {
                    throw new IOException("o QuickJS baixado não executou corretamente");
                }
                return result;
            });
        } catch (IOException | RuntimeException e) {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored) {
            }
            Diag.log("ytdlp", "QuickJS: não foi possível baixar " + version + " (" + e.getMessage() + ")");
            throw new IOException("Não foi possível baixar o QuickJS " + version + " do GitHub: " + e.getMessage(), e);
        }
        return installed;
    }

    private String extractBundledQuickJs(String asset, Path target, Path tmp) {
        try (InputStream in = YtDlp.class.getResourceAsStream("/qjs/" + asset)) {
            if (in == null) {
                return null;
            }
            Diag.log("ytdlp", "QuickJS embutido no aplicativo (" + asset + "): instalando em " + target);
            Files.deleteIfExists(tmp);
            Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING);
            if (Files.size(tmp) < 200_000) {
                Files.deleteIfExists(tmp);
                Diag.log("ytdlp", "QuickJS: o recurso embutido parece incompleto");
                return null;
            }
            String installed = finishQuickJs(tmp, target, "embutido");
            if (installed == null) {
                Diag.log("ytdlp", "QuickJS: o recurso embutido não executou; tentando baixar do GitHub");
            }
            return installed;
        } catch (IOException | RuntimeException e) {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored) {
            }
            Diag.log("ytdlp", "QuickJS: não foi possível extrair o recurso embutido (" + e + ")");
            return null;
        }
    }

    /**
     * Confere o binário em {@code tmp} ({@code --version}), move-o para {@code target}
     * (atômico quando possível) e devolve o caminho absoluto, ou {@code null} se o
     * binário não executar.
     */
    private String finishQuickJs(Path tmp, Path target, String origem) {
        try {
            tmp.toFile().setExecutable(true, false);
            ProcessResult check = runner.run(List.of(tmp.toAbsolutePath().toString(), "--version"),
                    Duration.ofSeconds(10));
            if (!check.ok()) {
                Files.deleteIfExists(tmp);
                Diag.log("ytdlp", "QuickJS: o arquivo " + origem + " não executou (--version)");
                return null;
            }
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicFailed) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            target.toFile().setExecutable(true, false);
            Diag.log("ytdlp", "QuickJS instalado em " + target + " (" + check.stdout().trim() + ")");
            return target.toAbsolutePath().toString();
        } catch (IOException | InterruptedException | RuntimeException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored) {
            }
            Diag.log("ytdlp", "QuickJS: falha ao instalar o arquivo " + origem + " (" + e + ")");
            return null;
        }
    }

    /** Caminho do QuickJS em uso (o do app, o baixado ou o do sistema), ou {@code null} se não houver. */
    public Path quickJsPath() {
        for (String candidate : runtimeCandidates("quickjs")) {
            Path path = Path.of(candidate);
            if (!Files.isRegularFile(path)) {
                continue;
            }
            try {
                ProcessResult result = runner.run(List.of(candidate, "--version"), Duration.ofSeconds(5));
                if (result.ok()) {
                    return path.toAbsolutePath();
                }
            } catch (IOException | InterruptedException e) {
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        return null;
    }

    /** Versão do QuickJS instalado (ex.: {@code 0.19.0}), ou texto vazio se não houver. */
    public String quickJsVersion() {
        Path path = quickJsPath();
        if (path == null) {
            return "";
        }
        try {
            ProcessResult result = runner.run(List.of(path.toString(), "--version"), Duration.ofSeconds(5));
            if (result.ok()) {
                return result.stdout().trim().lines().findFirst().orElse("").replaceFirst("^v", "");
            }
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
        }
        return "";
    }

    /** Refaz a detecção dos runtimes de JavaScript (depois de instalar ou atualizar o QuickJS). */
    public void refreshJsRuntimes() {
        jsRuntimes = null;
        jsRuntimeDetectionStarted.set(false);
        startJsRuntimeDetection();
    }

    /**
     * Cookies do navegador padrão do computador, usados quando o YouTube pede
     * verificação anti-bot e o operador não configurou cookies próprios: primeiro
     * o arquivo de cookies automático do Palco (reexportado do navegador se
     * estiver velho); se não houver, o próprio navegador direto.
     */
    public List<String> autoCookieOptions() {
        if (!legacyCookieOptions().isEmpty()) {
            return List.of();
        }
        cookies.ensureFresh();
        List<String> auto = cookies.options();
        if (!auto.isEmpty()) {
            return auto;
        }
        return DefaultBrowser.detect()
                .map(browser -> List.of("--cookies-from-browser", browser))
                .orElse(List.of());
    }

    /**
     * Reexporta os cookies do navegador e devolve os argumentos de autenticação
     * atualizados (para repetir uma chamada que falhou por verificação/recusa).
     */
    public List<String> refreshCookieOptions() {
        refreshCookies();
        return authOptions();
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
        List<String> js = jsRuntimeOptions();
        if (!js.isEmpty()) {
            // O momento em que o runtime de JavaScript é chamado (junto com o
            // yt-dlp) e qual runtime foi usado, para investigar demora/erro.
            Diag.log("ytdlp", "Runtime JS chamado: " + describeJsRuntimes(js)
                    + " — yt-dlp " + summarizeArgs(args));
        }
        cmd.addAll(js);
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
            return "O YouTube pediu uma verificação anti-bot. O Palco já usou os cookies do seu navegador padrão "
                    + "automaticamente; entre no YouTube por esse navegador (com a conta conectada) e tente de novo.";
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
