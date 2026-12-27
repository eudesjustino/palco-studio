package br.com.palco.ytdlp;

import br.com.palco.core.AppPaths;
import br.com.palco.core.AppSettings;
import br.com.palco.core.Net;
import br.com.palco.core.ProcessResult;
import br.com.palco.core.ProcessRunner;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Consulta e instala novas versões do yt-dlp diretamente das releases oficiais no GitHub.
 *
 * <p>O yt-dlp é a peça que se adapta às mudanças do YouTube; manter o binário atualizado
 * é o que garante que a resolução e o download continuem funcionando.</p>
 */
public final class YtDlpUpdater {
    public static final String RELEASES_LATEST = "https://github.com/yt-dlp/yt-dlp/releases/latest";
    public static final String DOWNLOAD_BASE = "https://github.com/yt-dlp/yt-dlp/releases/download/";

    private final AppPaths paths;
    private final Supplier<AppSettings> settings;
    private final ProcessRunner runner = new ProcessRunner();

    public YtDlpUpdater(AppPaths paths, Supplier<AppSettings> settings) {
        this.paths = paths;
        this.settings = settings;
    }

    /** Última versão publicada (tag, ex.: {@code 2026.12.12}), lida do redirecionamento de /releases/latest. */
    public Optional<String> latestVersion() throws IOException, InterruptedException {
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        HttpRequest request = HttpRequest.newBuilder(URI.create(RELEASES_LATEST))
                .timeout(Duration.ofSeconds(20))
                .header("User-Agent", "PalcoStudio")
                .GET()
                .build();
        return Net.retry("consultar a última versão do yt-dlp", () -> {
            HttpResponse<Void> response = client.send(request, HttpResponse.BodyHandlers.discarding());
            String location = response.headers().firstValue("Location").orElse("");
            String tag = tagFromLocation(location);
            if (tag == null) {
                // Alguns proxies seguem o redirecionamento; nesse caso a URI final traz a tag.
                tag = tagFromLocation(response.uri().toString());
            }
            if (tag != null) {
                return Optional.of(tag);
            }
            int code = response.statusCode();
            String message = "O GitHub não informou a última versão do yt-dlp (HTTP " + code + ").";
            if (Net.isTransient(code) || code == 200) {
                throw new IOException(message);
            }
            throw new Net.PermanentException(message);
        });
    }

    /** Extrai a tag de uma URL como {@code https://github.com/yt-dlp/yt-dlp/releases/tag/2026.12.12}. */
    public static String tagFromLocation(String location) {
        if (location == null) {
            return null;
        }
        int idx = location.indexOf("/releases/tag/");
        if (idx < 0) {
            return null;
        }
        String rest = location.substring(idx + "/releases/tag/".length());
        int end = rest.indexOf('/');
        if (end >= 0) {
            rest = rest.substring(0, end);
        }
        int query = rest.indexOf('?');
        if (query >= 0) {
            rest = rest.substring(0, query);
        }
        rest = rest.trim();
        return rest.isEmpty() ? null : rest;
    }

    /** Compara duas versões por partes numéricas: &lt;0 se a &lt; b, 0 se iguais, &gt;0 se a &gt; b. */
    public static int compareVersions(String a, String b) {
        String[] pa = parts(a);
        String[] pb = parts(b);
        int n = Math.max(pa.length, pb.length);
        for (int i = 0; i < n; i++) {
            String sa = i < pa.length ? pa[i] : "0";
            String sb = i < pb.length ? pb[i] : "0";
            int cmp;
            try {
                cmp = Long.compare(Long.parseLong(sa), Long.parseLong(sb));
            } catch (NumberFormatException e) {
                cmp = sa.compareTo(sb);
            }
            if (cmp != 0) {
                return cmp;
            }
        }
        return 0;
    }

    private static String[] parts(String version) {
        if (version == null) {
            return new String[0];
        }
        String v = version.trim();
        if (v.startsWith("v") || v.startsWith("V")) {
            v = v.substring(1);
        }
        int cut = 0;
        while (cut < v.length() && (Character.isDigit(v.charAt(cut)) || v.charAt(cut) == '.')) {
            cut++;
        }
        v = v.substring(0, cut);
        if (v.isEmpty()) {
            return new String[0];
        }
        return v.split("\\.");
    }

    /** {@code true} se a versão candidata for mais nova que a atual (nunca sugere rebaixar). */
    public static boolean isNewer(String candidate, String current) {
        if (candidate == null || candidate.isBlank()) {
            return false;
        }
        if (current == null || current.isBlank()) {
            return true;
        }
        return compareVersions(candidate, current) > 0;
    }

    /** Onde o binário atualizado é gravado: caminho configurado ou {@code <pasta do app>/bin}. */
    public Path target() {
        AppSettings s = settings.get();
        String configured = s == null ? "" : s.ytDlpPath;
        if (configured != null && !configured.isBlank()) {
            return Path.of(configured.trim()).toAbsolutePath();
        }
        String binary = isWindows() ? "yt-dlp.exe" : "yt-dlp";
        return paths.appHome().resolve("bin").resolve(binary).toAbsolutePath();
    }

    public static String assetName() {
        return isWindows() ? "yt-dlp.exe" : "yt-dlp";
    }

    /**
     * Baixa e instala a versão indicada em {@link #target()}. Valida o executável baixado
     * (rodando {@code --version}) antes de substituir o atual.
     *
     * @param version  tag publicada, ex.: {@code 2026.12.12}
     * @param progress recebe mensagens curtas de andamento (pode ser {@code null})
     * @return o caminho do binário instalado
     */
    public Path install(String version, Consumer<String> progress) throws IOException, InterruptedException {
        if (version == null || version.isBlank()) {
            throw new IOException("Versão do yt-dlp não informada.");
        }
        Path target = target();
        Path dir = target.getParent();
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            throw new IOException("Não foi possível criar a pasta " + dir + " para atualizar o yt-dlp.", e);
        }
        if (!Files.isWritable(dir)) {
            throw new IOException("Sem permissão para gravar em " + dir
                    + ". Execute o Palco Studio de uma pasta gravável (ou como administrador) para atualizar o yt-dlp.");
        }
        String asset = assetName();
        URI url = URI.create(DOWNLOAD_BASE + version + "/" + asset);
        Path tmp = dir.resolve(asset + ".new");
        Files.deleteIfExists(tmp);

        notify(progress, "Baixando yt-dlp " + version + "...");
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(15))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
        HttpRequest request = HttpRequest.newBuilder(url)
                .timeout(Duration.ofMinutes(5))
                .header("User-Agent", "PalcoStudio")
                .GET()
                .build();
        try {
            Net.retry("baixar yt-dlp " + version, progress, () -> {
                Files.deleteIfExists(tmp);
                HttpResponse<Path> response = client.send(request, HttpResponse.BodyHandlers.ofFile(tmp));
                if (response.statusCode() != 200) {
                    Files.deleteIfExists(tmp);
                    String message = "O GitHub respondeu " + response.statusCode() + " ao baixar o yt-dlp " + version + ".";
                    if (Net.isTransient(response.statusCode())) {
                        throw new IOException(message);
                    }
                    throw new Net.PermanentException(message);
                }
                long size = Files.size(tmp);
                if (size < 100_000) {
                    Files.deleteIfExists(tmp);
                    throw new IOException("o arquivo baixado do yt-dlp chegou incompleto (" + size + " bytes)");
                }
                notify(progress, "Validando o yt-dlp baixado...");
                tmp.toFile().setExecutable(true, false);
                ProcessResult check = runner.run(java.util.List.of(tmp.toAbsolutePath().toString(), "--version"),
                        Duration.ofSeconds(20));
                if (!check.ok() || check.stdout().isBlank()) {
                    Files.deleteIfExists(tmp);
                    throw new IOException("o yt-dlp baixado não executou corretamente");
                }
                return check.stdout().trim();
            });
        } catch (IOException e) {
            Files.deleteIfExists(tmp);
            String message = e instanceof Net.PermanentException ? e.getMessage()
                    : "O arquivo baixado do yt-dlp parece incompleto ou não executou. O arquivo atual foi mantido. (" + e.getMessage() + ")";
            throw new IOException(message, e);
        }

        notify(progress, "Instalando yt-dlp " + version + "...");
        try {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException atomicFailed) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
        target.toFile().setExecutable(true, false);
        return target;
    }

    private static void notify(Consumer<String> progress, String message) {
        if (progress != null) {
            try {
                progress.accept(message);
            } catch (RuntimeException ignored) {
            }
        }
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }
}
