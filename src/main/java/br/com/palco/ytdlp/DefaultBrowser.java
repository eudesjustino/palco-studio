package br.com.palco.ytdlp;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * Descobre o navegador padrão do sistema para o yt-dlp ler os cookies dele
 * ({@code --cookies-from-browser}) quando o YouTube pede verificação anti-bot.
 */
public final class DefaultBrowser {
    private DefaultBrowser() {
    }

    /** Nome do navegador como o yt-dlp entende (chrome, edge, firefox...), se detectado. */
    public static Optional<String> detect() {
        String env = System.getenv("PALCO_DEFAULT_BROWSER");
        if (env != null && !env.isBlank()) {
            return Optional.of(env.trim().toLowerCase(Locale.ROOT));
        }
        try {
            String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
            if (os.contains("win")) {
                return detectWindows();
            }
            if (os.contains("mac")) {
                return detectMac();
            }
            return detectLinux();
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    /** Traduz o ProgId do registro do Windows (ex.: ChromeHTML) para o nome do yt-dlp. */
    static Optional<String> fromProgId(String progId) {
        if (progId == null) {
            return Optional.empty();
        }
        String v = progId.trim().toLowerCase(Locale.ROOT);
        if (v.startsWith("chrome")) {
            return Optional.of("chrome");
        }
        if (v.startsWith("msedge")) {
            return Optional.of("edge");
        }
        if (v.startsWith("firefox")) {
            return Optional.of("firefox");
        }
        if (v.startsWith("brave")) {
            return Optional.of("brave");
        }
        if (v.startsWith("opera")) {
            return Optional.of("opera");
        }
        if (v.startsWith("vivaldi")) {
            return Optional.of("vivaldi");
        }
        if (v.startsWith("chromium")) {
            return Optional.of("chromium");
        }
        return Optional.empty();
    }

    /** Traduz o .desktop do navegador padrão no Linux (ex.: google-chrome.desktop). */
    static Optional<String> fromDesktopFile(String desktop) {
        if (desktop == null) {
            return Optional.empty();
        }
        String v = desktop.trim().toLowerCase(Locale.ROOT);
        if (v.startsWith("firefox")) {
            return Optional.of("firefox");
        }
        if (v.startsWith("google-chrome") || v.startsWith("chrome")) {
            return Optional.of("chrome");
        }
        if (v.startsWith("chromium")) {
            return Optional.of("chromium");
        }
        if (v.startsWith("microsoft-edge") || v.startsWith("msedge")) {
            return Optional.of("edge");
        }
        if (v.startsWith("brave")) {
            return Optional.of("brave");
        }
        if (v.startsWith("opera")) {
            return Optional.of("opera");
        }
        if (v.startsWith("vivaldi")) {
            return Optional.of("vivaldi");
        }
        return Optional.empty();
    }

    private static Optional<String> detectWindows() {
        String out = run("reg", "query",
                "HKCU\\Software\\Microsoft\\Windows\\Shell\\Associations\\UrlAssociations\\https\\UserChoice",
                "/v", "ProgId");
        for (String line : out.split("\\R")) {
            if (line.contains("ProgId")) {
                String[] parts = line.trim().split("\\s+");
                if (parts.length > 0) {
                    Optional<String> browser = fromProgId(parts[parts.length - 1]);
                    if (browser.isPresent()) {
                        return browser;
                    }
                }
            }
        }
        return Optional.empty();
    }

    private static Optional<String> detectMac() {
        String out = run("defaults", "read",
                "com.apple.LaunchServices/com.apple.launchservices.secure", "LSHandlers");
        String lower = out.toLowerCase(Locale.ROOT);
        if (lower.contains("google.chrome")) {
            return Optional.of("chrome");
        }
        if (lower.contains("firefox")) {
            return Optional.of("firefox");
        }
        if (lower.contains("microsoft.edge")) {
            return Optional.of("edge");
        }
        if (lower.contains("brave")) {
            return Optional.of("brave");
        }
        return Optional.empty();
    }

    private static Optional<String> detectLinux() {
        String out = run("xdg-settings", "get", "default-web-browser");
        for (String line : out.split("\\R")) {
            Optional<String> browser = fromDesktopFile(line);
            if (browser.isPresent()) {
                return browser;
            }
        }
        return Optional.empty();
    }

    private static String run(String... command) {
        Process process = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(command);
            pb.redirectErrorStream(true);
            process = pb.start();
            String out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (!process.waitFor(3, TimeUnit.SECONDS)) {
                process.destroyForcibly();
            }
            return out;
        } catch (IOException e) {
            return "";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "";
        } finally {
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }
}
