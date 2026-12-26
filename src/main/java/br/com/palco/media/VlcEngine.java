package br.com.palco.media;

import javafx.scene.image.ImageView;
import uk.co.caprica.vlcj.factory.MediaPlayerFactory;
import uk.co.caprica.vlcj.factory.discovery.NativeDiscovery;
import uk.co.caprica.vlcj.javafx.videosurface.ImageViewVideoSurface;
import uk.co.caprica.vlcj.player.embedded.EmbeddedMediaPlayer;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Inicializa o VLC nativo e cria players com superfície JavaFX (ImageView).
 * Se o VLC não estiver instalado, o app continua abrindo e informa o problema.
 */
public final class VlcEngine implements AutoCloseable {
    private final MediaPlayerFactory factory;
    private final String error;
    private final boolean available;

    public VlcEngine(Path appHome) {
        MediaPlayerFactory created = null;
        String failure = "";
        try {
            configureCommonLibraryPaths(appHome);
            boolean found = new NativeDiscovery().discover();
            if (!found) {
                configureCommonLibraryPaths(appHome);
                found = new NativeDiscovery().discover();
            }
            if (!found) {
                failure = "VLC não encontrado. Instale o VLC 3.0 ou superior (VideoLAN) para reproduzir vídeos.";
            } else {
                List<String> options = new ArrayList<>();
                Path bundledPlugins = appHome == null ? null : appHome.resolve("vlc").resolve("plugins");
                if (bundledPlugins != null && Files.isDirectory(bundledPlugins)) {
                    options.add("--plugin-path=" + bundledPlugins.toAbsolutePath());
                }
                options.add("--no-video-title-show");
                options.add("--no-snapshot-preview");
                options.add("--quiet");
                options.add("--no-osd");
                options.add("--avcodec-hw=any");
                options.add("--no-metadata-network-access");
                created = new MediaPlayerFactory(options);
            }
        } catch (Throwable t) {
            failure = "Não foi possível inicializar o VLC: " + (t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage());
        }
        this.factory = created;
        this.available = created != null;
        this.error = failure;
    }

    private static void configureCommonLibraryPaths(Path appHome) {
        List<String> candidates = new ArrayList<>();
        if (appHome != null) {
            candidates.add(appHome.resolve("vlc").toAbsolutePath().toString());
            candidates.add(appHome.resolve("vlc").resolve("lib").toAbsolutePath().toString());
            candidates.add(appHome.resolve("vlc").resolve("lib64").toAbsolutePath().toString());
        }
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("win")) {
            candidates.add("C:\\Program Files\\VideoLAN\\VLC");
            candidates.add("C:\\Program Files (x86)\\VideoLAN\\VLC");
        } else if (os.contains("mac")) {
            candidates.add("/Applications/VLC.app/Contents/MacOS/lib");
        } else {
            candidates.add("/usr/lib/aarch64-linux-gnu");
            candidates.add("/usr/lib/x86_64-linux-gnu");
            candidates.add("/usr/lib64");
            candidates.add("/usr/lib");
            candidates.add("/usr/local/lib");
        }
        String existing = System.getProperty("jna.library.path", "");
        StringBuilder joined = new StringBuilder(existing == null ? "" : existing);
        for (String candidate : candidates) {
            if (new File(candidate).isDirectory() && !joined.toString().contains(candidate)) {
                if (joined.length() > 0) {
                    joined.append(File.pathSeparator);
                }
                joined.append(candidate);
            }
        }
        if (joined.length() > 0) {
            System.setProperty("jna.library.path", joined.toString());
        }
    }

    public boolean available() {
        return available;
    }

    public String error() {
        return error;
    }

    public EmbeddedMediaPlayer newEmbeddedPlayer(ImageView imageView) {
        if (!available) {
            throw new IllegalStateException(error);
        }
        EmbeddedMediaPlayer player = factory.mediaPlayers().newEmbeddedMediaPlayer();
        player.videoSurface().set(new ImageViewVideoSurface(imageView));
        return player;
    }

    @Override
    public void close() {
        if (factory != null) {
            try {
                factory.release();
            } catch (Throwable ignored) {
            }
        }
    }
}
