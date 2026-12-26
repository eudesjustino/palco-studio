package br.com.palco.media;

import javafx.scene.image.ImageView;
import uk.co.caprica.vlcj.binding.internal.libvlc_media_stats_t;
import uk.co.caprica.vlcj.binding.internal.libvlc_media_t;
import uk.co.caprica.vlcj.binding.lib.LibVlc;
import uk.co.caprica.vlcj.media.MediaSlaveType;
import uk.co.caprica.vlcj.player.base.MediaPlayer;
import uk.co.caprica.vlcj.player.base.MediaPlayerEventAdapter;
import uk.co.caprica.vlcj.player.base.State;
import uk.co.caprica.vlcj.player.embedded.EmbeddedMediaPlayer;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

/**
 * Encapsula um EmbeddedMediaPlayer do VLCJ e expõe uma API pequena e segura
 * para o PlaybackService. Eventos nativos são repassados ao listener.
 *
 * <p>O VLC só aceita volume/mudo depois que a saída de áudio existe (algo que
 * acontece alguns instantes após o início da reprodução), por isso o estado
 * desejado é reaplicado a cada atualização de tempo até coincidir com o que o
 * player está usando de fato.</p>
 */
public final class PlayerSession {
    public interface Listener {
        default void onPlaying() {
        }

        default void onPaused() {
        }

        default void onStopped() {
        }

        default void onFinished() {
        }

        default void onTime(long millis) {
        }

        default void onLength(long millis) {
        }

        default void onError() {
        }

        default void onBuffering(float percent) {
        }
    }

    private static final boolean SEEK_DEBUG = Boolean.getBoolean("palco.seek.debug");

    /**
     * User-Agent de navegador para o VLC quando o servidor recusa o padrão do
     * player ("VLC/3.0.21 LibVLC/3.0.21"). As URLs que o YouTube entrega ao
     * cliente web costumam ser recusadas (403) para clientes que não parecem
     * um navegador; repetir a reprodução com este User-Agent resolve a maioria
     * desses casos.
     */
    public static final String BROWSER_USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
            + "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
    private static final String YOUTUBE_REFERRER = "https://www.youtube.com/";

    private final EmbeddedMediaPlayer player;
    private final String name;
    private final Listener listener;
    private volatile long seekTarget = -1;
    private volatile long seekRequestedAt;
    /**
     * Ponto (ms) para onde a mídia deve ir assim que o vídeo realmente começar
     * (modo "posicionar por seek": o VLC abre do 0 e só então pula para o
     * ponto). -1 quando não há nada a fazer.
     */
    private volatile long deferredSeekTarget = -1;
    /** Player sem áudio (espelho do show): não cria saída de som nenhuma. */
    private final boolean silent;
    private volatile int desiredVolume = 80;
    private volatile boolean desiredMute;
    private volatile boolean released;

    /**
     * Fila de comandos de controle (pausar, retomar, buscar posição, volume,
     * mudo). O VLC responde a esses comandos pela thread de entrada: enquanto
     * ela está ocupada (conectando, carregando do buffer, rede lenta) a chamada
     * fica esperando — e já chegou a prender a thread da interface por mais de
     * um minuto. Por isso eles rodam sempre aqui, em ordem, fora da interface.
     */
    private final ExecutorService control;

    public PlayerSession(VlcEngine engine, ImageView imageView, String name, Listener listener) {
        this(engine, imageView, name, false, listener);
    }

    public PlayerSession(VlcEngine engine, ImageView imageView, String name, boolean silent, Listener listener) {
        this.listener = listener;
        this.name = name;
        this.silent = silent;
        this.control = Executors.newSingleThreadExecutor(
                r -> Thread.ofVirtual().name("palco-vlc-ctl-" + name).unstarted(r));
        this.player = engine.newEmbeddedPlayer(imageView);
        this.player.events().addMediaPlayerEventListener(new MediaPlayerEventAdapter() {
            @Override
            public void playing(MediaPlayer mediaPlayer) {
                applyAudio();
                if (SEEK_DEBUG && seekRequestedAt > 0 && (System.nanoTime() - seekRequestedAt) / 1_000_000 < 10000) {
                    System.out.println("[seek] " + name + " tocando de novo " + (System.nanoTime() - seekRequestedAt) / 1_000_000 + " ms após o pedido");
                }
                if (!released) {
                    listener.onPlaying();
                }
            }

            @Override
            public void paused(MediaPlayer mediaPlayer) {
                if (!released) {
                    listener.onPaused();
                }
            }

            @Override
            public void stopped(MediaPlayer mediaPlayer) {
                if (!released) {
                    listener.onStopped();
                }
            }

            @Override
            public void finished(MediaPlayer mediaPlayer) {
                if (!released) {
                    listener.onFinished();
                }
            }

            @Override
            public void timeChanged(MediaPlayer mediaPlayer, long newTime) {
                syncAudio();
                applyDeferredSeek(newTime);
                if (SEEK_DEBUG && seekTarget >= 0 && Math.abs(newTime - seekTarget) <= 1500) {
                    System.out.println("[seek] " + name + " chegou em " + newTime + " ms em " + (System.nanoTime() - seekRequestedAt) / 1_000_000 + " ms");
                    seekTarget = -1;
                } else if (SEEK_DEBUG && seekRequestedAt > 0 && (System.nanoTime() - seekRequestedAt) / 1_000_000 < 10000) {
                    System.out.println("[seek] " + name + " t=" + newTime + " em " + (System.nanoTime() - seekRequestedAt) / 1_000_000 + " ms estado=" + mediaPlayer.status().state());
                }
                if (!released) {
                    listener.onTime(newTime);
                }
            }

            @Override
            public void lengthChanged(MediaPlayer mediaPlayer, long newLength) {
                if (!released) {
                    listener.onLength(newLength);
                }
            }

            @Override
            public void error(MediaPlayer mediaPlayer) {
                if (!released) {
                    listener.onError();
                }
            }

            @Override
            public void buffering(MediaPlayer mediaPlayer, float newCache) {
                syncAudio();
                if (SEEK_DEBUG && seekRequestedAt > 0 && (System.nanoTime() - seekRequestedAt) / 1_000_000 < 10000) {
                    System.out.println("[seek] " + name + " buffering " + newCache + "% em " + (System.nanoTime() - seekRequestedAt) / 1_000_000 + " ms");
                }
                if (!released) {
                    listener.onBuffering(newCache);
                }
            }
        });
    }

    public boolean play(ResolvedStream stream, int volume) {
        return play(stream, volume, false);
    }

    /**
     * @param browserUserAgent quando {@code true} e o stream é remoto, o VLC se
     *                         apresenta como um navegador (User-Agent + Referer
     *                         do YouTube) ao buscar o vídeo.
     */
    public boolean play(ResolvedStream stream, int volume, boolean browserUserAgent) {
        return play(stream, volume, browserUserAgent, 0L, false);
    }

    /**
     * Toca o stream começando em {@code startMillis} (0 = do início).
     *
     * <p>O ponto inicial vai como opção {@code :start-time} da mídia — o VLC já
     * abre a conexão no ponto pedido, sem decodificar o trecho anterior. Quando
     * vídeo e áudio vêm em conexões separadas (DASH), o áudio é um "slave" da
     * mesma mídia e herda a opção; em raros casos o VLC encerra a mídia logo ao
     * abrir com essa opção — nesse caso o chamador repete com
     * {@code startBySeek = true} (ver {@link #play(ResolvedStream, int, boolean, long, boolean)}).</p>
     */
    public boolean play(ResolvedStream stream, int volume, boolean browserUserAgent, long startMillis) {
        return play(stream, volume, browserUserAgent, startMillis, false);
    }

    /**
     * @param startBySeek quando {@code true}, ignora {@code :start-time}: a mídia
     *                    abre do início e é posicionada em {@code startMillis} assim
     *                    que o vídeo realmente começa (primeiro tempo > 0). É o
     *                    caminho alternativo para quando o VLC não lida bem com
     *                    {@code :start-time} num stream DASH (vídeo + áudio slave).
     */
    public boolean play(ResolvedStream stream, int volume, boolean browserUserAgent, long startMillis,
                        boolean startBySeek) {
        if (released) {
            return false;
        }
        this.desiredVolume = clamp(volume);
        this.deferredSeekTarget = startMillis > 0 && startBySeek ? startMillis : -1;
        List<String> startOptions = startMillis > 0 && !startBySeek
                ? List.of(String.format(java.util.Locale.ROOT, ":start-time=%.3f", startMillis / 1000.0))
                : List.of();
        boolean browser = browserUserAgent && !stream.local();
        List<String> browserOptions = browser
                ? List.of(":http-user-agent=" + BROWSER_USER_AGENT, ":http-referrer=" + YOUTUBE_REFERRER)
                : List.of();
        boolean ok;
        if (stream.local()) {
            List<String> options = baseOptions(":file-caching=200");
            options.addAll(startOptions);
            ok = player.media().play(stream.localFile().toAbsolutePath().toString(), options.toArray(String[]::new));
        } else if (stream.audioUrl() != null && !stream.audioUrl().isBlank()) {
            // Vídeo e áudio em conexões separadas (DASH). O áudio entra como
            // "slave" da mídia (libvlc_media_add_slave), o mecanismo suportado
            // pelo VLC 3 — a opção textual :input-slave não funciona em todas
            // as plataformas.
            List<String> options = baseOptions(concat(":network-caching=450", ":http-reconnect", browserOptions).toArray(String[]::new));
            options.addAll(startOptions);
            ok = player.media().prepare(stream.mediaUrl(), options.toArray(String[]::new));
            if (ok) {
                if (!silent) {
                    player.media().addSlave(MediaSlaveType.AUDIO, stream.audioUrl(), true);
                }
                player.controls().play();
            }
        } else {
            // Arquivo progressivo único: buffer curto para começar quase imediatamente.
            List<String> options = baseOptions(concat(":network-caching=300", ":http-reconnect", browserOptions).toArray(String[]::new));
            options.addAll(startOptions);
            ok = player.media().play(stream.mediaUrl(), options.toArray(String[]::new));
        }
        applyAudio();
        return ok;
    }

    /**
     * Modo "posicionar por seek": no primeiro tempo informado depois que o vídeo
     * realmente começou a tocar, pula para o ponto pedido (uma única vez). O
     * seek vai para a fila de controle (nunca roda na thread de eventos do VLC,
     * onde prenderia o player).
     */
    private void applyDeferredSeek(long newTime) {
        long target = deferredSeekTarget;
        if (target <= 0 || newTime <= 0 || released) {
            return;
        }
        deferredSeekTarget = -1;
        post(() -> {
            try {
                player.controls().setTime(target);
            } catch (RuntimeException ignored) {
            }
        });
    }

    private static List<String> concat(String first, String second, List<String> rest) {
        List<String> all = new ArrayList<>(2 + rest.size());
        all.add(first);
        all.add(second);
        all.addAll(rest);
        return all;
    }

    private List<String> baseOptions(String... extra) {
        List<String> options = new ArrayList<>();
        options.add(":no-video-title-show");
        // Salta direto para o ponto pedido (sem decodificar quadros intermediários):
        // o seek responde rápido e o vídeo volta a tocar em menos tempo.
        options.add(":input-fast-seek");
        for (String option : extra) {
            options.add(option);
        }
        if (silent) {
            options.add(":no-audio");
        }
        return options;
    }

    /** Enfileira um comando de controle; ignorado depois da liberação. */
    private void post(Runnable task) {
        if (released) {
            return;
        }
        try {
            control.execute(() -> {
                if (released) {
                    return;
                }
                try {
                    task.run();
                } catch (RuntimeException ignored) {
                }
            });
        } catch (RejectedExecutionException ignored) {
        }
    }

    private void applyAudio() {
        post(this::applyAudioNow);
    }

    private void applyAudioNow() {
        if (silent) {
            return;
        }
        try {
            player.audio().setVolume(desiredVolume);
            player.audio().setMute(desiredMute);
        } catch (RuntimeException ignored) {
        }
    }

    /**
     * Reaplica volume/mudo enquanto o VLC ainda não estiver usando exatamente o
     * estado desejado (a saída de áudio demora alguns instantes para existir e
     * o VLC pode iniciar com o volume/mudo salvo da sessão anterior).
     */
    private void syncAudio() {
        if (silent || released) {
            return;
        }
        try {
            if (player.audio().volume() != desiredVolume || player.audio().isMute() != desiredMute) {
                applyAudio();
            }
        } catch (RuntimeException ignored) {
        }
    }

    public void togglePause() {
        post(() -> {
            if (player.status().isPlaying()) {
                player.controls().setPause(true);
            } else if (player.status().state() == State.PAUSED) {
                player.controls().setPause(false);
            } else {
                player.controls().play();
            }
        });
    }

    public void pause() {
        post(() -> {
            if (player.status().isPlaying()) {
                player.controls().setPause(true);
            }
        });
    }

    public void stop() {
        if (!released) {
            player.controls().stop();
        }
    }

    /**
     * Para a reprodução sem bloquear quem chamou. O stop do VLC espera a thread
     * de entrada terminar — num stream de rede travado isso pode levar vários
     * segundos, então nunca deve rodar na thread da interface (era o que
     * congelava o app ao trocar de vídeo ou ao fechar a prévia/o show).
     */
    public void stopAsync() {
        if (released) {
            return;
        }
        Thread.ofVirtual().name("palco-vlc-stop-" + name).start(() -> {
            try {
                player.controls().stop();
            } catch (RuntimeException ignored) {
            }
        });
    }

    public void seek(long millis) {
        if (released) {
            return;
        }
        final long requested = Math.max(0, millis);
        if (SEEK_DEBUG) {
            seekTarget = requested;
            seekRequestedAt = System.nanoTime();
            System.out.println("[seek] " + name + " pedido " + requested + " ms");
        }
        // O comprimento da mídia e o posicionamento são tratados na fila de
        // controle do player: consultar o VLC pela thread da interface pode
        // esperar a thread de entrada (ocupada conectando/carregando) e travar
        // a janela do operador.
        post(() -> {
            long length = player.status().length();
            long target = length > 0 ? Math.min(requested, length) : requested;
            player.controls().setTime(target);
        });
    }

    /**
     * Quantos bytes o VLC já leu do arquivo/stream atual (0 se ainda não há
     * leitura; -1 quando o player não está tocando ou a estatística não está
     * disponível). Usado para desenhar o trecho já carregado na barra de
     * progresso, sem nenhuma requisição extra à rede.
     */
    public long readBytes() {
        if (released) {
            return -1;
        }
        try {
            libvlc_media_t media = LibVlc.libvlc_media_player_get_media(player.mediaPlayerInstance());
            if (media == null) {
                return -1;
            }
            try {
                libvlc_media_stats_t stats = new libvlc_media_stats_t();
                if (LibVlc.libvlc_media_get_stats(media, stats) == 0) {
                    return -1;
                }
                return Integer.toUnsignedLong(stats.i_read_bytes);
            } finally {
                LibVlc.libvlc_media_release(media);
            }
        } catch (Throwable ignored) {
            return -1;
        }
    }

    public void setVolume(int volume) {
        desiredVolume = clamp(volume);
        applyAudio();
    }

    public int volume() {
        return desiredVolume;
    }

    public void setMute(boolean mute) {
        desiredMute = mute;
        applyAudio();
    }

    public boolean isMuted() {
        return desiredMute;
    }

    public boolean isPlaying() {
        return !released && player.status().isPlaying();
    }

    public boolean isPaused() {
        return !released && player.status().state() == State.PAUSED;
    }

    public long time() {
        return released ? 0 : Math.max(0, player.status().time());
    }

    public long length() {
        return released ? 0 : Math.max(0, player.status().length());
    }

    public void release() {
        if (released) {
            return;
        }
        released = true;
        control.shutdownNow();
        try {
            player.controls().stop();
        } catch (RuntimeException ignored) {
        }
        try {
            player.release();
        } catch (RuntimeException ignored) {
        }
    }

    /**
     * Libera o player em segundo plano (stop + release do VLC podem demorar em
     * streams de rede). A partir daqui o player não dispara mais eventos nem
     * aceita comandos. Devolve a thread que faz a liberação, para quem quiser
     * aguardar no encerramento do app.
     */
    public Thread releaseAsync() {
        if (released) {
            return null;
        }
        released = true;
        control.shutdownNow();
        return Thread.ofVirtual().name("palco-vlc-release-" + name).start(() -> {
            try {
                player.controls().stop();
            } catch (RuntimeException ignored) {
            }
            try {
                player.release();
            } catch (RuntimeException ignored) {
            }
        });
    }

    private static int clamp(int volume) {
        return Math.max(0, Math.min(100, volume));
    }
}
