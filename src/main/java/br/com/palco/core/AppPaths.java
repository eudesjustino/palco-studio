package br.com.palco.core;

import br.com.palco.Launcher;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.nio.file.Paths;

/**
 * Centraliza a resolução de diretórios. O app pode ser executado a partir do
 * código-fonte, de um JAR ou de uma distribuição empacotada.
 */
public final class AppPaths {
    private final Path dataDir;
    private final Path appHome;
    private final Path settingsFile;
    private final Path downloadsDir;
    private final Path downloadsIndex;
    private final Path thumbnailsDir;
    private final Path queueFile;
    private final Path tmpDir;
    private final Path logsDir;

    private AppPaths(Path dataDir, Path appHome) {
        this.dataDir = dataDir.toAbsolutePath().normalize();
        this.appHome = appHome.toAbsolutePath().normalize();
        this.settingsFile = this.dataDir.resolve("settings.json");
        this.downloadsDir = this.dataDir.resolve("downloads");
        this.downloadsIndex = this.dataDir.resolve("downloads.json");
        this.thumbnailsDir = this.dataDir.resolve("thumbnails");
        this.queueFile = this.dataDir.resolve("queue.json");
        this.tmpDir = this.dataDir.resolve("tmp");
        this.logsDir = this.dataDir.resolve("logs");
    }

    public static AppPaths create() {
        Path home = Paths.get(System.getProperty("user.home", "."));
        String dataProp = System.getProperty("palco.dataDir");
        String dataEnv = System.getenv("PALCO_DATA_DIR");
        Path dataDir;
        if (notBlank(dataProp)) {
            dataDir = Paths.get(dataProp);
        } else if (notBlank(dataEnv)) {
            dataDir = Paths.get(dataEnv);
        } else {
            dataDir = home.resolve(".palco-studio");
        }
        return new AppPaths(dataDir, detectAppHome());
    }

    private static Path detectAppHome() {
        String prop = System.getProperty("palco.home");
        if (notBlank(prop)) {
            return Paths.get(prop);
        }
        String env = System.getenv("PALCO_HOME");
        if (notBlank(env)) {
            return Paths.get(env);
        }
        try {
            Path code = Paths.get(Launcher.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            Path dir = Files.isDirectory(code) ? code : code.getParent();
            if (dir != null) {
                Path name = dir.getFileName();
                if (name != null && (name.toString().equals("classes") || name.toString().equals("target"))) {
                    Path parent = dir.getParent();
                    if (parent != null && Files.exists(parent.resolve("pom.xml"))) {
                        return parent;
                    }
                }
                return dir;
            }
        } catch (URISyntaxException | RuntimeException ignored) {
            // usa o diretório corrente como última alternativa
        }
        return Paths.get("").toAbsolutePath();
    }

    public void createDirectories() throws IOException {
        Files.createDirectories(dataDir);
        Files.createDirectories(downloadsDir);
        Files.createDirectories(thumbnailsDir);
        Files.createDirectories(tmpDir);
        Files.createDirectories(logsDir);
    }

    public Path dataDir() {
        return dataDir;
    }

    public Path appHome() {
        return appHome;
    }

    public Path settingsFile() {
        return settingsFile;
    }

    public Path downloadsDir() {
        return downloadsDir;
    }

    public Path downloadsIndex() {
        return downloadsIndex;
    }

    public Path thumbnailsDir() {
        return thumbnailsDir;
    }

    /** Fila/sequência de reprodução salva entre execuções do aplicativo. */
    public Path queueFile() {
        return queueFile;
    }

    public Path tmpDir() {
        return tmpDir;
    }

    public Path logsDir() {
        return logsDir;
    }

    public Path resolveDownloadDir(String override) {
        if (notBlank(override)) {
            return Paths.get(override).toAbsolutePath().normalize();
        }
        return downloadsDir;
    }

    /**
     * Pasta do dia dentro da pasta de downloads (ex.: .../downloads/2026-12-25).
     * Vídeos baixados no mesmo dia ficam juntos na mesma pasta.
     */
    public Path dailyDownloadDir(String override, LocalDate day) {
        LocalDate date = day == null ? LocalDate.now() : day;
        return resolveDownloadDir(override).resolve(date.toString());
    }

    private static boolean notBlank(String value) {
        return value != null && !value.isBlank();
    }
}
