package br.com.palco.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import br.com.palco.core.AppPaths;
import br.com.palco.core.AppSettings;
import br.com.palco.core.Diag;
import br.com.palco.core.Net;
import br.com.palco.core.ProcessResult;
import br.com.palco.core.ProcessRunner;
import br.com.palco.download.DownloadService;
import br.com.palco.ytdlp.YtDlp;
import br.com.palco.ytdlp.YtDlpUpdater;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Gerencia os binários externos que o Palco usa: yt-dlp (busca, resolução e
 * download), QuickJS (runtime de JavaScript exigido pelo YouTube) e ffmpeg
 * (junta vídeo e áudio nos downloads).
 *
 * <p>Para cada um informa a pasta, a versão em uso e se está pronto, e oferece
 * a atualização com um clique: consulta a última versão publicada, baixa com
 * novas tentativas automáticas, valida o executável ({@code --version}) e só
 * então substitui o binário atual.</p>
 */
public final class BinaryManager {
    public static final String YTDLP = "yt-dlp";
    public static final String QUICKJS = "quickjs";
    public static final String FFMPEG = "ffmpeg";

    public static final String QUICKJS_RELEASES_LATEST = "https://github.com/quickjs-ng/quickjs/releases/latest";
    public static final String FFMPEG_WINDOWS_URL = "https://www.gyan.dev/ffmpeg/builds/ffmpeg-release-essentials.zip";
    public static final String FFMPEG_BASE = "https://github.com/BtbN/FFmpeg-Builds/releases/download/latest/";
    public static final String FFMPEG_DOWNLOAD = "https://github.com/BtbN/FFmpeg-Builds/releases/download/";
    public static final String YTDLP_RELEASES_API = "https://api.github.com/repos/yt-dlp/yt-dlp/releases?per_page=20";
    public static final String QUICKJS_RELEASES_API = "https://api.github.com/repos/quickjs-ng/quickjs/releases?per_page=20";
    public static final String FFMPEG_RELEASES_API = "https://api.github.com/repos/BtbN/FFmpeg-Builds/releases?per_page=12";

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern FFMPEG_BUILD = Pattern.compile("ffmpeg-(N-\\d+)");
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("dd/MM/yyyy");

    /** Situação de um binário: onde está, qual versão e se está pronto para uso. */
    public record Binary(String id, String name, String role, Path file, String directory, String version,
                         boolean ok, String note) {
    }

    /** Resultado de uma atualização: se mudou algo, onde ficou e o que dizer ao operador. */
    public record UpdateResult(boolean changed, Path file, String version, String message) {
    }

    /**
     * Uma versão publicada que pode ser instalada: {@code tag} é a identificação no
     * GitHub (ex.: "2026.12.12", "v0.18.0", "autobuild-2026-12-25-12-42"), {@code label}
     * é o texto da lista (ex.: "v2026.12.12 · 13/12/2026 · última") e {@code url}/
     * {@code asset} o pacote a baixar (usados pelo ffmpeg).
     */
    public record VersionOption(String tag, String label, boolean latest, String url, String asset) {
        @Override
        public String toString() {
            return label;
        }
    }

    private final AppPaths paths;
    private final YtDlp ytDlp;
    private final YtDlpUpdater ytDlpUpdater;
    private final ProcessRunner runner = new ProcessRunner();

    public BinaryManager(AppPaths paths, Supplier<AppSettings> settings, YtDlp ytDlp) {
        this.paths = paths;
        this.ytDlp = ytDlp;
        this.ytDlpUpdater = new YtDlpUpdater(paths, settings);
    }

    // ------------------------------------------------------------------ situação

    public List<Binary> all() {
        return List.of(ytDlp(), quickJs(), ffmpeg());
    }

    public Binary ytDlp() {
        boolean ok = ytDlp.isAvailable();
        String resolved = ytDlp.resolvedPath();
        String version = ok && ytDlp.version() != null ? ytDlp.version() : "";
        return new Binary(YTDLP, "yt-dlp", "Busca, resolução e download dos vídeos do YouTube",
                fileOf(resolved), directoryLabel(resolved), version, ok,
                ok ? "" : "Não localizado — use “Atualizar” para baixar o yt-dlp do GitHub.");
    }

    public Binary quickJs() {
        Path path = ytDlp.quickJsPath();
        String version = path == null ? "" : ytDlp.quickJsVersion();
        return new Binary(QUICKJS, "QuickJS", "Runtime de JavaScript que libera os formatos do YouTube",
                path, path == null ? "—" : String.valueOf(path.getParent()), version, path != null,
                path == null ? "Não instalado — use “Atualizar” para instalar o QuickJS embutido no aplicativo." : "");
    }

    public Binary ffmpeg() {
        Path dir = DownloadService.findFfmpegDir(paths.appHome());
        String exe = isWindows() ? "ffmpeg.exe" : "ffmpeg";
        Path file = dir == null ? null : dir.resolve(exe);
        String version = "";
        if (file != null && Files.isRegularFile(file)) {
            version = ffmpegVersion(file);
        }
        boolean ok = file != null && Files.isRegularFile(file) && !version.isBlank();
        String note = ok ? "" : "Não encontrado — opcional para tocar; use “Atualizar” para baixar o ffmpeg ("
                + ffmpegSizeHint() + ").";
        return new Binary(FFMPEG, "ffmpeg", "Junta vídeo e áudio nos downloads (1080p, 4K)", file,
                dir == null ? "—" : dir.toString(), version, ok, note);
    }

    /** Pasta e versão em texto curto (ex.: "v2026.12.12 em C:\\Palco\\bin"). */
    public static String summary(Binary binary) {
        if (binary == null) {
            return "";
        }
        String version = binary.version() == null || binary.version().isBlank() ? "não encontrado" : "v" + binary.version();
        return version + " em " + binary.directory();
    }

    // ------------------------------------------------------------------ atualização

    /** Atualiza o binário indicado ({@link #YTDLP}, {@link #QUICKJS} ou {@link #FFMPEG}). */
    public UpdateResult update(String id, Consumer<String> progress) throws IOException, InterruptedException {
        if (YTDLP.equals(id)) {
            return updateYtDlp(progress);
        }
        if (QUICKJS.equals(id)) {
            return updateQuickJs(progress);
        }
        if (FFMPEG.equals(id)) {
            return updateFfmpeg(progress);
        }
        throw new IOException("Binário desconhecido: " + id);
    }

    // ------------------------------------------------------------------ versões publicadas

    /**
     * Lista as versões publicadas do binário, da mais nova para a mais antiga; a
     * primeira é a última ({@link VersionOption#latest()}). yt-dlp e QuickJS vêm das
     * releases do GitHub; o ffmpeg, dos builds do BtbN (a última e os builds diários).
     */
    public List<VersionOption> availableVersions(String id) throws IOException, InterruptedException {
        String name = displayName(id);
        try {
            if (YTDLP.equals(id)) {
                return parseTagReleases(getText(YTDLP_RELEASES_API, "consultar as versões do yt-dlp no GitHub"), 20);
            }
            if (QUICKJS.equals(id)) {
                return parseTagReleases(getText(QUICKJS_RELEASES_API, "consultar as versões do QuickJS no GitHub"), 20);
            }
            if (FFMPEG.equals(id)) {
                return parseFfmpegReleases(getText(FFMPEG_RELEASES_API, "consultar as versões do ffmpeg no GitHub"),
                        System.getProperty("os.name"), System.getProperty("os.arch"), 10);
            }
        } catch (IOException e) {
            throw new IOException("Não foi possível consultar as versões do " + name + " no GitHub: "
                    + Net.reason(e), e);
        }
        throw new IOException("Binário desconhecido: " + id);
    }

    /**
     * Instala uma versão específica escolhida pelo operador (não precisa ser a última):
     * baixa com novas tentativas automáticas, valida e só então substitui o binário.
     */
    public UpdateResult installVersion(String id, VersionOption option, Consumer<String> progress)
            throws IOException, InterruptedException {
        if (option == null || option.tag() == null || option.tag().isBlank()) {
            throw new IOException("Escolha uma versão para instalar.");
        }
        if (YTDLP.equals(id)) {
            return installYtDlpVersion(option.tag(), progress);
        }
        if (QUICKJS.equals(id)) {
            return installQuickJsVersion(option.tag(), progress);
        }
        if (FFMPEG.equals(id)) {
            if (option.latest()) {
                return updateFfmpeg(progress);
            }
            if (option.asset() == null || option.url() == null) {
                throw new IOException("A versão " + option.label() + " do ffmpeg não tem pacote para "
                        + systemLabel() + ".");
            }
            UpdateResult result = installFfmpeg(option.asset(), option.url(), progress);
            return new UpdateResult(result.changed(), result.file(), result.version(),
                    "ffmpeg instalado na versão " + result.version() + ".");
        }
        throw new IOException("Binário desconhecido: " + id);
    }

    /** Baixa e instala o yt-dlp na tag indicada (ex.: "2026.12.06"), mais nova ou não. */
    public UpdateResult installYtDlpVersion(String tag, Consumer<String> progress)
            throws IOException, InterruptedException {
        notify(progress, "Baixando yt-dlp v" + normalizeTag(tag) + "...");
        Path installed = ytDlpUpdater.install(tag, progress);
        ytDlp.probe();
        ytDlp.refreshJsRuntimes();
        String version = ytDlp.isAvailable() && ytDlp.version() != null && !ytDlp.version().isBlank()
                ? ytDlp.version() : normalizeTag(tag);
        Diag.log("tools", "yt-dlp instalado em " + installed + " (v" + version + ")");
        return new UpdateResult(true, installed, version, "yt-dlp instalado na versão v" + version + ".");
    }

    /** Baixa e instala o QuickJS (quickjs-ng) na tag indicada (ex.: "v0.18.0"). */
    public UpdateResult installQuickJsVersion(String tag, Consumer<String> progress)
            throws IOException, InterruptedException {
        String asset = YtDlp.quickJsAsset(System.getProperty("os.name"), System.getProperty("os.arch"));
        if (asset == null) {
            throw new IOException("A instalação do QuickJS não está disponível para " + systemLabel() + ".");
        }
        String installed = ytDlp.quickJsVersion();
        if (ytDlp.quickJsPath() != null && normalizeTag(tag).equals(normalizeTag(installed))) {
            return new UpdateResult(false, ytDlp.quickJsPath(), installed,
                    "O QuickJS já está na versão v" + installed + ".");
        }
        notify(progress, "Baixando QuickJS " + tag + " (" + asset + ")...");
        Path path = ytDlp.installQuickJs(tag);
        String version = ytDlp.quickJsVersion();
        Diag.log("tools", "QuickJS instalado em " + path + " (" + version + ")");
        return new UpdateResult(true, path, version, "QuickJS instalado na versão v" + version + ".");
    }

    private static String normalizeTag(String tag) {
        if (tag == null) {
            return "";
        }
        String t = tag.trim();
        return t.startsWith("v") || t.startsWith("V") ? t.substring(1) : t;
    }

    private static String displayName(String id) {
        return switch (id == null ? "" : id) {
            case QUICKJS -> "QuickJS";
            case FFMPEG -> "ffmpeg";
            default -> "yt-dlp";
        };
    }

    private static String getText(String url, String what) throws IOException, InterruptedException {
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(15))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(25))
                .header("User-Agent", "PalcoStudio")
                .header("Accept", "application/vnd.github+json")
                .GET()
                .build();
        return Net.retry(what, () -> {
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            int code = response.statusCode();
            if (code == 200) {
                return response.body();
            }
            String message = "o GitHub respondeu HTTP " + code + " ao listar as versões";
            if (Net.isTransient(code)) {
                throw new IOException(message);
            }
            throw new Net.PermanentException(message);
        });
    }

    /**
     * Lê a resposta da API de releases do GitHub (yt-dlp, quickjs-ng) e devolve as
     * versões publicadas, ignorando rascunhos e pré-lançamentos. A primeira é a última.
     */
    static List<VersionOption> parseTagReleases(String json, int limit) {
        List<VersionOption> out = new ArrayList<>();
        JsonNode root = readJson(json);
        if (root == null || !root.isArray()) {
            return out;
        }
        for (JsonNode release : root) {
            if (release.path("draft").asBoolean(false) || release.path("prerelease").asBoolean(false)) {
                continue;
            }
            String tag = release.path("tag_name").asText("").trim();
            if (tag.isEmpty()) {
                continue;
            }
            boolean latest = out.isEmpty();
            String date = dateLabel(release.path("published_at").asText(""));
            String label = "v" + normalizeTag(tag) + (date.isEmpty() ? "" : " · " + date) + (latest ? " · última" : "");
            out.add(new VersionOption(tag, label, latest, null, null));
            if (out.size() >= limit) {
                break;
            }
        }
        return out;
    }

    /**
     * Lê a resposta da API de releases do BtbN (FFmpeg-Builds): a release "latest" e os
     * builds diários ("autobuild-AAAA-MM-DD-HH-MM"), ficando só com os que têm pacote
     * para o sistema e a arquitetura deste computador.
     */
    static List<VersionOption> parseFfmpegReleases(String json, String osName, String osArch, int limit) {
        List<VersionOption> out = new ArrayList<>();
        JsonNode root = readJson(json);
        if (root == null || !root.isArray()) {
            return out;
        }
        for (JsonNode release : root) {
            if (release.path("draft").asBoolean(false) || release.path("prerelease").asBoolean(false)) {
                continue;
            }
            String tag = release.path("tag_name").asText("").trim();
            if (tag.isEmpty()) {
                continue;
            }
            List<String> names = new ArrayList<>();
            for (JsonNode asset : release.path("assets")) {
                names.add(asset.path("name").asText(""));
            }
            String asset = ffmpegAssetInRelease(tag, names, osName, osArch);
            if (asset == null) {
                continue;
            }
            boolean latest = out.isEmpty();
            String date = dateLabel(release.path("published_at").asText(""));
            String build = ffmpegBuildLabel(asset);
            String label;
            if (latest) {
                label = "Última" + (date.isEmpty() ? "" : " · build de " + date);
            } else {
                label = (date.isEmpty() ? tag : "Build de " + date) + (build.isEmpty() ? "" : " (" + build + ")");
            }
            String url = latest ? null : FFMPEG_DOWNLOAD + tag + "/" + asset;
            out.add(new VersionOption(tag, label, latest, url, asset));
            if (out.size() >= limit) {
                break;
            }
        }
        return out;
    }

    /** Sufixo dos pacotes do BtbN para o sistema e a arquitetura (ou {@code null}). */
    static String ffmpegReleaseSuffix(String osName, String osArch) {
        String os = osName == null ? "" : osName.toLowerCase(Locale.ROOT);
        String arch = osArch == null ? "" : osArch.toLowerCase(Locale.ROOT);
        boolean arm = arch.contains("aarch64") || arch.contains("arm64");
        boolean x86 = arch.contains("x86_64") || arch.contains("amd64") || arch.contains("x64");
        if (os.contains("win")) {
            return x86 ? "-win64-gpl.zip" : null;
        }
        if (os.contains("linux")) {
            if (x86) {
                return "-linux64-gpl.tar.xz";
            }
            if (arm) {
                return "-linuxarm64-gpl.tar.xz";
            }
        }
        return null;
    }

    /**
     * Escolhe, entre os arquivos de uma release do BtbN, o pacote do ffmpeg para este
     * computador: o build master ({@code ffmpeg-master-latest-…} ou {@code ffmpeg-N-…}),
     * nunca os "shared" nem os de outras plataformas ou ramos.
     */
    static String ffmpegAssetInRelease(String tag, List<String> assets, String osName, String osArch) {
        String suffix = ffmpegReleaseSuffix(osName, osArch);
        if (suffix == null || assets == null) {
            return null;
        }
        String master = "latest".equals(tag) ? "ffmpeg-master-latest" + suffix : null;
        String snapshot = null;
        String masterFallback = null;
        for (String name : assets) {
            if (name == null || !name.endsWith(suffix)) {
                continue;
            }
            if (master != null && name.equals(master)) {
                return name;
            }
            if (name.startsWith("ffmpeg-N-") && snapshot == null) {
                snapshot = name;
            }
            if (name.startsWith("ffmpeg-master-latest") && masterFallback == null) {
                masterFallback = name;
            }
        }
        return snapshot != null ? snapshot : masterFallback;
    }

    /** {@code "ffmpeg-N-130772-g8f210b5753-linux64-gpl.tar.xz"} → {@code "N-130772"}; master → "". */
    static String ffmpegBuildLabel(String asset) {
        if (asset == null) {
            return "";
        }
        Matcher m = FFMPEG_BUILD.matcher(asset);
        return m.find() ? m.group(1) : "";
    }

    /** {@code "2026-12-25T12:42:00Z"} → {@code "25/12/2026"} (ou "" se não der para ler). */
    static String dateLabel(String iso) {
        if (iso == null || iso.length() < 10) {
            return "";
        }
        try {
            return LocalDate.parse(iso.substring(0, 10)).format(DAY);
        } catch (RuntimeException e) {
            return "";
        }
    }

    private static JsonNode readJson(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return JSON.readTree(json);
        } catch (IOException e) {
            return null;
        }
    }

    /** Consulta a última versão do yt-dlp no GitHub e instala se for mais nova (ou se não houver nenhum). */
    public UpdateResult updateYtDlp(Consumer<String> progress) throws IOException, InterruptedException {
        notify(progress, "Consultando a última versão do yt-dlp no GitHub...");
        String latest = ytDlpUpdater.latestVersion().orElse(null);
        if (latest == null || latest.isBlank()) {
            throw new IOException("Não foi possível descobrir a última versão publicada do yt-dlp.");
        }
        String current = ytDlp.isAvailable() && ytDlp.version() != null ? ytDlp.version() : "";
        if (!current.isBlank() && !YtDlpUpdater.isNewer(latest, current)) {
            return new UpdateResult(false, fileOf(ytDlp.resolvedPath()), current,
                    "O yt-dlp já está na última versão (v" + current + ").");
        }
        Path installed = ytDlpUpdater.install(latest, progress);
        ytDlp.probe();
        ytDlp.refreshJsRuntimes();
        String version = ytDlp.isAvailable() && ytDlp.version() != null && !ytDlp.version().isBlank()
                ? ytDlp.version() : latest;
        return new UpdateResult(true, installed, version, "yt-dlp atualizado para v" + version + ".");
    }

    /**
     * Consulta a última versão do QuickJS (quickjs-ng) no GitHub e instala se for mais
     * nova. Sem QuickJS instalado, instala o que vem embutido no aplicativo (sem internet).
     */
    public UpdateResult updateQuickJs(Consumer<String> progress) throws IOException, InterruptedException {
        String asset = YtDlp.quickJsAsset(System.getProperty("os.name"), System.getProperty("os.arch"));
        if (asset == null) {
            throw new IOException("A atualização automática do QuickJS não está disponível para "
                    + systemLabel() + ".");
        }
        String installed = ytDlp.quickJsVersion();
        String latest = null;
        notify(progress, "Consultando a última versão do QuickJS (quickjs-ng) no GitHub...");
        try {
            latest = latestTag(QUICKJS_RELEASES_LATEST);
        } catch (IOException e) {
            if (installed.isBlank()) {
                // Sem internet, mas o QuickJS embutido no aplicativo resolve.
                Path path = ytDlp.installBundledQuickJs();
                if (path != null) {
                    String version = ytDlp.quickJsVersion();
                    return new UpdateResult(true, path, version, "QuickJS " + version + " instalado (embutido no aplicativo).");
                }
            }
            throw new IOException("Não foi possível consultar a última versão do QuickJS no GitHub: "
                    + Net.reason(e), e);
        }
        if (latest != null && YtDlpUpdater.isNewer(latest, installed)) {
            notify(progress, "Baixando QuickJS " + latest + " (" + asset + ")...");
            Path path = ytDlp.installQuickJs(latest);
            String version = ytDlp.quickJsVersion();
            return new UpdateResult(true, path, version, "QuickJS atualizado para v" + version + ".");
        }
        if (installed.isBlank()) {
            notify(progress, "Instalando o QuickJS embutido no aplicativo (" + YtDlp.bundledQuickJsVersion() + ")...");
            Path path = ytDlp.installBundledQuickJs();
            if (path == null) {
                path = ytDlp.installQuickJs(YtDlp.bundledQuickJsVersion());
            }
            String version = ytDlp.quickJsVersion();
            return new UpdateResult(true, path, version, "QuickJS " + version + " instalado.");
        }
        return new UpdateResult(false, ytDlp.quickJsPath(), installed,
                "O QuickJS já está na última versão (v" + installed + ").");
    }

    /**
     * Baixa e instala o ffmpeg (com ffprobe) mais recente para este sistema na pasta
     * {@code bin} do aplicativo. No Windows usa o build "essentials" do gyan.dev; no
     * Linux, os builds do BtbN (GPL). O pacote é extraído em pasta temporária, o
     * executável é validado ({@code -version}) e só então substitui o atual.
     */
    public UpdateResult updateFfmpeg(Consumer<String> progress) throws IOException, InterruptedException {
        String osName = System.getProperty("os.name");
        String osArch = System.getProperty("os.arch");
        String asset = ffmpegAsset(osName, osArch);
        String url = ffmpegUrl(osName, osArch);
        if (asset == null || url == null) {
            throw new IOException("A atualização automática do ffmpeg não está disponível para " + systemLabel()
                    + ". Baixe o ffmpeg manualmente e coloque ffmpeg e ffprobe em " + paths.appHome().resolve("bin") + ".");
        }
        return installFfmpeg(asset, url, progress);
    }

    /** Baixa o pacote {@code asset} de {@code url}, extrai, valida e instala ffmpeg + ffprobe em {@code bin}. */
    private UpdateResult installFfmpeg(String asset, String url, Consumer<String> progress)
            throws IOException, InterruptedException {
        Path dir = writableBinDir();
        if (dir == null) {
            throw new IOException("Sem permissão para gravar em " + paths.appHome().resolve("bin")
                    + ". Execute o Palco Studio de uma pasta gravável (ou como administrador) para atualizar o ffmpeg.");
        }
        Path tmpDir = Files.createTempDirectory("palco-ffmpeg");
        try {
            Path archive = tmpDir.resolve(asset);
            notify(progress, "Baixando ffmpeg (" + asset + ", " + ffmpegSizeHint() + ")...");
            download(url, archive, "baixar ffmpeg (" + asset + ")", "Baixando ffmpeg", progress);
            if (Files.size(archive) < 5_000_000) {
                throw new IOException("O arquivo do ffmpeg baixado parece incompleto. Tente novamente.");
            }
            notify(progress, "Extraindo ffmpeg e ffprobe...");
            List<Path> files = asset.endsWith(".zip") ? extractZip(archive, tmpDir) : extractTarXz(archive, tmpDir);
            String exe = isWindows() ? ".exe" : "";
            Path ffmpegBin = findByName(files, "ffmpeg" + exe);
            Path ffprobeBin = findByName(files, "ffprobe" + exe);
            if (ffmpegBin == null) {
                throw new IOException("O pacote do ffmpeg baixado não trouxe o executável ffmpeg.");
            }
            notify(progress, "Validando o ffmpeg baixado...");
            ffmpegBin.toFile().setExecutable(true, false);
            ProcessResult check = runner.run(List.of(ffmpegBin.toAbsolutePath().toString(), "-version"),
                    Duration.ofSeconds(20));
            if (!check.ok()) {
                throw new IOException("O ffmpeg baixado não executou corretamente. O arquivo atual foi mantido.");
            }
            notify(progress, "Instalando ffmpeg em " + dir + "...");
            Path target = dir.resolve("ffmpeg" + exe);
            installFile(ffmpegBin, target);
            if (ffprobeBin != null) {
                installFile(ffprobeBin, dir.resolve("ffprobe" + exe));
            }
            String version = parseFfmpegVersion(check.stdout());
            Diag.log("tools", "ffmpeg instalado em " + target + " (" + version + ")");
            return new UpdateResult(true, target, version, "ffmpeg atualizado para " + version + ".");
        } finally {
            deleteRecursively(tmpDir);
        }
    }

    // ------------------------------------------------------------------ ffmpeg: origem e extração

    /** Nome do pacote do ffmpeg para o sistema e a arquitetura (ou {@code null} se não houver). */
    static String ffmpegAsset(String osName, String osArch) {
        String os = osName == null ? "" : osName.toLowerCase(Locale.ROOT);
        String arch = osArch == null ? "" : osArch.toLowerCase(Locale.ROOT);
        boolean arm = arch.contains("aarch64") || arch.contains("arm64");
        boolean x86 = arch.contains("x86_64") || arch.contains("amd64") || arch.contains("x64");
        if (os.contains("win")) {
            return x86 ? "ffmpeg-release-essentials.zip" : null;
        }
        if (os.contains("linux")) {
            if (x86) {
                return "ffmpeg-master-latest-linux64-gpl.tar.xz";
            }
            if (arm) {
                return "ffmpeg-master-latest-linuxarm64-gpl.tar.xz";
            }
        }
        return null;
    }

    /** Endereço de download do pacote do ffmpeg (ou {@code null} se não houver). */
    static String ffmpegUrl(String osName, String osArch) {
        String asset = ffmpegAsset(osName, osArch);
        if (asset == null) {
            return null;
        }
        return asset.startsWith("ffmpeg-release") ? FFMPEG_WINDOWS_URL : FFMPEG_BASE + asset;
    }

    private String ffmpegSizeHint() {
        String asset = ffmpegAsset(System.getProperty("os.name"), System.getProperty("os.arch"));
        return asset != null && asset.endsWith(".zip") ? "~120 MB" : "~60 MB";
    }

    /** {@code "ffmpeg version 6.1.1-3ubuntu5 Copyright ..."} → {@code "6.1.1-3ubuntu5"}. */
    static String parseFfmpegVersion(String output) {
        if (output == null) {
            return "";
        }
        for (String line : output.split("\\R")) {
            int idx = line.indexOf("version ");
            if (idx < 0) {
                continue;
            }
            String rest = line.substring(idx + "version ".length()).trim();
            int space = rest.indexOf(' ');
            String token = space > 0 ? rest.substring(0, space) : rest;
            token = token.replaceAll("[^0-9A-Za-z._-]", "");
            if (!token.isEmpty()) {
                return token;
            }
        }
        return "";
    }

    private String ffmpegVersion(Path file) {
        try {
            ProcessResult result = runner.run(List.of(file.toAbsolutePath().toString(), "-version"), Duration.ofSeconds(8));
            if (result.ok()) {
                return parseFfmpegVersion(result.stdout());
            }
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
        }
        return "";
    }

    private static List<Path> extractZip(Path archive, Path tmpDir) throws IOException {
        List<Path> out = new ArrayList<>();
        Path dest = Files.createDirectories(tmpDir.resolve("extracted"));
        try (ZipFile zip = new ZipFile(archive.toFile())) {
            var entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (entry.isDirectory()) {
                    continue;
                }
                String name = entry.getName().replace('\\', '/');
                String base = name.substring(name.lastIndexOf('/') + 1);
                if (!(base.equals("ffmpeg") || base.equals("ffmpeg.exe") || base.equals("ffprobe")
                        || base.equals("ffprobe.exe")) || !name.contains("bin/")) {
                    continue;
                }
                Path target = dest.resolve(base);
                try (InputStream in = zip.getInputStream(entry)) {
                    Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
                }
                out.add(target);
            }
        }
        return out;
    }

    private List<Path> extractTarXz(Path archive, Path tmpDir) throws IOException, InterruptedException {
        Path dest = Files.createDirectories(tmpDir.resolve("extracted"));
        ProcessResult result = runner.run(List.of("tar", "-xJf", archive.toAbsolutePath().toString(), "-C",
                dest.toAbsolutePath().toString(), "--wildcards", "*/bin/ffmpeg", "*/bin/ffprobe"),
                Duration.ofMinutes(5));
        if (!result.ok()) {
            String detail = result.combinedOutput().lines().findFirst().orElse("");
            throw new IOException("Não foi possível extrair o pacote do ffmpeg (o sistema precisa do comando tar com "
                    + "suporte a xz): " + detail);
        }
        try (Stream<Path> walk = Files.walk(dest)) {
            return walk.filter(Files::isRegularFile)
                    .filter(p -> {
                        String n = p.getFileName().toString();
                        return n.equals("ffmpeg") || n.equals("ffprobe");
                    })
                    .sorted(Comparator.comparing(Path::toString))
                    .toList();
        }
    }

    private static Path findByName(List<Path> files, String name) {
        for (Path file : files) {
            if (file.getFileName().toString().equals(name)) {
                return file;
            }
        }
        return null;
    }

    private static void installFile(Path src, Path target) throws IOException {
        try {
            Files.move(src, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException atomicFailed) {
            Files.copy(src, target, StandardCopyOption.REPLACE_EXISTING);
        }
        target.toFile().setExecutable(true, false);
    }

    private static void deleteRecursively(Path dir) {
        if (dir == null) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                }
            });
        } catch (IOException ignored) {
        }
    }

    // ------------------------------------------------------------------ download com retentativas

    /**
     * Baixa {@code url} para {@code dest} com novas tentativas: cada tentativa apaga o
     * arquivo parcial, baixa de novo e informa o percentual (quando o servidor manda o
     * tamanho). Só depois de esgotar as tentativas a falha é lançada.
     */
    private void download(String url, Path dest, String what, String label, Consumer<String> progress)
            throws IOException, InterruptedException {
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(20))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofMinutes(20))
                .header("User-Agent", "PalcoStudio")
                .GET()
                .build();
        Net.retry(what, progress, () -> {
            Files.deleteIfExists(dest);
            HttpResponse<InputStream> response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
            int code = response.statusCode();
            if (code != 200) {
                try (InputStream ignored = response.body()) {
                    // descarta o corpo para liberar a conexão
                }
                if (Net.isTransient(code)) {
                    throw new IOException("o servidor respondeu HTTP " + code);
                }
                throw new Net.PermanentException("O servidor respondeu HTTP " + code + " ao baixar o ffmpeg.");
            }
            long total = response.headers().firstValueAsLong("Content-Length").orElse(-1L);
            long read = 0;
            int lastPercent = -10;
            long lastNotify = 0;
            try (InputStream in = response.body(); OutputStream out = Files.newOutputStream(dest)) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    read += n;
                    long now = System.currentTimeMillis();
                    if (total > 0 && now - lastNotify > 1500) {
                        int percent = (int) (read * 100 / total);
                        if (percent >= lastPercent + 5) {
                            lastPercent = percent;
                            lastNotify = now;
                            notify(progress, label + "... " + percent + "% ("
                                    + (read / 1_048_576) + " de " + (total / 1_048_576) + " MB)");
                        }
                    }
                }
            }
            if (total > 0 && read < total) {
                throw new IOException("o download chegou incompleto (" + read + " de " + total + " bytes)");
            }
            return null;
        });
    }

    // ------------------------------------------------------------------ utilidades

    private static String latestTag(String releasesLatestUrl) throws IOException, InterruptedException {
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        HttpRequest request = HttpRequest.newBuilder(URI.create(releasesLatestUrl))
                .timeout(Duration.ofSeconds(20))
                .header("User-Agent", "PalcoStudio")
                .GET()
                .build();
        return Net.retry("consultar " + releasesLatestUrl, () -> {
            HttpResponse<Void> response = client.send(request, HttpResponse.BodyHandlers.discarding());
            String location = response.headers().firstValue("Location").orElse("");
            String tag = YtDlpUpdater.tagFromLocation(location);
            if (tag == null) {
                tag = YtDlpUpdater.tagFromLocation(response.uri().toString());
            }
            if (tag != null) {
                return tag;
            }
            int code = response.statusCode();
            String message = "O GitHub não informou a última versão publicada (HTTP " + code + ").";
            if (Net.isTransient(code) || code == 200) {
                throw new IOException(message);
            }
            throw new Net.PermanentException(message);
        });
    }

    /** Arquivo executável contido em {@code resolved} (ex.: "/opt/bin/yt-dlp"), ou {@code null}. */
    static Path fileOf(String resolved) {
        String first = firstToken(resolved);
        if (first == null || first.equals("python") || first.equals("python3")) {
            return null;
        }
        Path path = Path.of(first);
        return path.isAbsolute() ? path : null;
    }

    /** Pasta do executável em {@code resolved} (texto para a tela), nunca {@code null}. */
    static String directoryLabel(String resolved) {
        String first = firstToken(resolved);
        if (first == null) {
            return "—";
        }
        if (first.equals("python") || first.equals("python3")) {
            return "Python (módulo yt_dlp, sem pasta própria)";
        }
        Path path = Path.of(first);
        if (path.isAbsolute()) {
            return path.getParent() == null ? path.toString() : path.getParent().toString();
        }
        return "PATH do sistema (" + first + ")";
    }

    private static String firstToken(String resolved) {
        if (resolved == null || resolved.isBlank()) {
            return null;
        }
        return resolved.trim().split("\\s+")[0];
    }

    private Path writableBinDir() {
        for (Path dir : List.of(paths.appHome().resolve("bin"), paths.dataDir().resolve("bin"))) {
            try {
                Files.createDirectories(dir);
                if (Files.isWritable(dir)) {
                    return dir;
                }
            } catch (IOException ignored) {
            }
        }
        return null;
    }

    private static String systemLabel() {
        return System.getProperty("os.name") + " " + System.getProperty("os.arch");
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    private static void notify(Consumer<String> progress, String message) {
        if (progress != null) {
            try {
                progress.accept(message);
            } catch (RuntimeException ignored) {
            }
        }
    }
}
