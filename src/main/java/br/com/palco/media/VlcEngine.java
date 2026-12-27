package br.com.palco.media;

import br.com.palco.core.Diag;
import javafx.scene.image.ImageView;
import uk.co.caprica.vlcj.factory.MediaPlayerFactory;
import uk.co.caprica.vlcj.factory.discovery.NativeDiscovery;
import uk.co.caprica.vlcj.javafx.videosurface.ImageViewVideoSurface;
import uk.co.caprica.vlcj.player.base.MediaPlayer;
import uk.co.caprica.vlcj.player.embedded.EmbeddedMediaPlayer;
import uk.co.caprica.vlcj.player.embedded.videosurface.VideoSurface;
import uk.co.caprica.vlcj.player.embedded.videosurface.callback.BufferFormat;
import uk.co.caprica.vlcj.player.embedded.videosurface.callback.BufferFormatCallbackAdapter;
import uk.co.caprica.vlcj.player.embedded.videosurface.callback.RenderCallback;
import uk.co.caprica.vlcj.player.embedded.videosurface.callback.format.RV32BufferFormat;

import java.io.File;
import java.awt.Dimension;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Inicializa o VLC nativo e cria players com superfície JavaFX (ImageView) ou
 * com entrega de quadros por callback (decodificação única, ver {@link LiveFrames}).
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

    /** Versão do VLC carregado (ex.: "3.0.20 Vetinari"); vazio se o VLC não estiver carregado. */
    public static String version() {
        try {
            String v = uk.co.caprica.vlcj.binding.lib.LibVlc.libvlc_get_version();
            return v == null ? "" : v.trim();
        } catch (Throwable ignored) {
            return "";
        }
    }

    public EmbeddedMediaPlayer newEmbeddedPlayer(ImageView imageView) {
        return newPlayer(new ImageViewVideoSurface(imageView));
    }

    /**
     * Player que entrega cada quadro decodificado ao sink (sem passar pelo
     * ImageView do VLCJ). É a base do modo "quadro a quadro": um único
     * decoder alimenta a tela do show e a aba "Ao vivo".
     */
    public EmbeddedMediaPlayer newFramePlayer(LiveFrames sink) {
        BufferFormatCallbackAdapter formats = new BufferFormatCallbackAdapter() {
            @Override
            public BufferFormat getBufferFormat(int sourceWidth, int sourceHeight) {
                // RV32 = pixels de 32 bits no formato nativo (BGRA em x86/ARM little-endian).
                return new RV32BufferFormat(sourceWidth, sourceHeight);
            }
        };
        RenderCallback render = new RenderCallback() {
            // O VLC entrega o buffer alinhado (ex.: 1080 -> 1088/1152 linhas) e
            // informa esse tamanho como "display"; a imagem de verdade tem o
            // tamanho do vídeo (videoDimension), que é o que deve ser exibido.
            private int bufferWidth = -1;
            private int bufferHeight = -1;
            private int visibleWidth;
            private int visibleHeight;

            @Override
            public void lock(MediaPlayer mediaPlayer) {
            }

            @Override
            public void display(MediaPlayer mediaPlayer, ByteBuffer[] buffers, BufferFormat format,
                                int displayWidth, int displayHeight) {
                if (buffers == null || buffers.length == 0 || format == null) {
                    return;
                }
                int bw = format.getWidth();
                int bh = format.getHeight();
                if (bw != bufferWidth || bh != bufferHeight) {
                    bufferWidth = bw;
                    bufferHeight = bh;
                    visibleWidth = 0;
                    visibleHeight = 0;
                }
                if (visibleWidth <= 0 || visibleHeight <= 0) {
                    Dimension real = null;
                    try {
                        real = mediaPlayer.video().videoDimension();
                    } catch (RuntimeException ignored) {
                    }
                    if (real != null && real.width > 0 && real.height > 0) {
                        visibleWidth = Math.min(real.width, bw);
                        visibleHeight = Math.min(real.height, bh);
                        Diag.log("play", "Quadro do VLC: buffer " + bw + "x" + bh + ", imagem "
                                + visibleWidth + "x" + visibleHeight);
                    }
                }
                int w = visibleWidth > 0 ? visibleWidth : bw;
                int h = visibleHeight > 0 ? visibleHeight : bh;
                sink.write(buffers[0], format, w, h);
            }

            @Override
            public void unlock(MediaPlayer mediaPlayer) {
            }
        };
        VideoSurface surface = factory.videoSurfaces().newVideoSurface(formats, render, true);
        return newPlayer(surface);
    }

    private EmbeddedMediaPlayer newPlayer(VideoSurface surface) {
        if (!available) {
            throw new IllegalStateException(error);
        }
        EmbeddedMediaPlayer player = factory.mediaPlayers().newEmbeddedMediaPlayer();
        player.videoSurface().set(surface);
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
