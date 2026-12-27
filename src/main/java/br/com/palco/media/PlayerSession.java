package br.com.palco.media;

import br.com.palco.media.engine.PlaybackEngine;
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
import java.util.concurrent.TimeUnit;

/**
 * Encapsula um EmbeddedMediaPlayer do VLCJ e expõe uma API pequena e segura
 * para o PlaybackService. Eventos nativos são repassados ao listener.
 *
 * <p>O VLC só aceita volume/mudo depois que a saída de áudio existe (algo que
 * acontece alguns instantes após o início da reprodução), por isso o estado
 * desejado é reaplicado a cada atualização de tempo até coincidir com o que o
 * player está usando de fato.</p>
 */
public final class PlayerSession implements PlaybackEngine {
    /** Mantido por compatibilidade: é o mesmo contrato de {@link PlaybackEngine.Listener}. */
    public interface Listener extends PlaybackEngine.Listener {
    }

    @Override
    public String engineName() {
        return "vlc";
    }

    @Override
    public String engineVersion() {
        return "VLC " + VlcEngine.version();
    }

    private static final boolean SEEK_DEBUG = Boolean.getBoolean("palco.seek.debug");

    /** Cache do VLC para arquivo local (vídeo já baixado). */
    private static final String LOCAL_CACHING = ":file-caching=200";
    /**
     * Cache do VLC para o relay local. O relay já entrega os bytes na hora
     * (estão no disco), então um cache curto basta: o vídeo começa assim que
     * os primeiros bytes do buffer chegam.
     */
    private static final String RELAY_CACHING = ":network-caching=250";
    /** Cache do VLC para o áudio DASH (também vem do relay local). */
    private static final String RELAY_AUDIO_CACHING = ":network-caching=200";

    private final EmbeddedMediaPlayer player;
    private final String name;
    private final PlaybackEngine.Listener listener;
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
    /** Duração da mídia atual (0 enquanto o VLC ainda não informou). */
    private volatile long lengthMillis;
    /** Fração do volume no fade-out do fim do vídeo (1.0 = volume normal). */
    private volatile double fadeFactor = 1.0;
    /** O fade do fim já está sendo descido por {@link #runFade()}. */
    private volatile boolean fading;
    /** Fade pedido pelo operador (ex.: "Encerrar show"): não depende da posição. */
    private volatile boolean manualFade;
    /** O operador mandou parar (botão Parar): não é fim de mídia. */
    private volatile boolean stopRequested;

    /**
     * Fila de comandos de controle (pausar, retomar, buscar posição, volume,
     * mudo). O VLC responde a esses comandos pela thread de entrada: enquanto
     * ela está ocupada (conectando, carregando do buffer, rede lenta) a chamada
     * fica esperando — e já chegou a prender a thread da interface por mais de
     * um minuto. Por isso eles rodam sempre aqui, em ordem, fora da interface.
     */
    private final ExecutorService control;
    /**
     * Fila única de parada/liberação. O VLC não pode receber stop e release ao
     * mesmo tempo, de duas threads diferentes: isso deixava o player (e a
     * instância do VLC) num estado ruim em que nenhum vídeo seguinte tocava.
     */
    private final ExecutorService closer;

    public PlayerSession(VlcEngine engine, ImageView imageView, String name, PlaybackEngine.Listener listener) {
        this(engine, imageView, name, false, listener);
    }

    public PlayerSession(VlcEngine engine, ImageView imageView, String name, boolean silent, PlaybackEngine.Listener listener) {
        this(name, silent, listener, engine.newEmbeddedPlayer(imageView));
    }

    /**
     * Player em modo "quadro a quadro": os quadros decodificados vão para o
     * sink compartilhado ({@link LiveFrames}) em vez de uma ImageView própria.
     */
    public PlayerSession(VlcEngine engine, LiveFrames frames, String name, PlaybackEngine.Listener listener) {
        this(engine, frames, name, false, listener);
    }

    /** Player "quadro a quadro" sem áudio (espelho da tela "Ao vivo"). */
    public PlayerSession(VlcEngine engine, LiveFrames frames, String name, boolean silent, PlaybackEngine.Listener listener) {
        this(name, silent, listener, engine.newFramePlayer(frames));
    }

    private PlayerSession(String name, boolean silent, PlaybackEngine.Listener listener, EmbeddedMediaPlayer player) {
        this.listener = listener;
        this.name = name;
        this.silent = silent;
        this.control = Executors.newSingleThreadExecutor(
                r -> Thread.ofVirtual().name("palco-vlc-ctl-" + name).unstarted(r));
        this.closer = Executors.newSingleThreadExecutor(
                r -> Thread.ofVirtual().name("palco-vlc-close-" + name).unstarted(r));
        this.player = player;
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
                updateFade(newTime);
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
                lengthMillis = newLength;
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

    public boolean play(PlaybackSource source, int volume) {
        return play(source, volume, 0L, false);
    }

    public boolean play(PlaybackSource source, int volume, long startMillis) {
        return play(source, volume, startMillis, false);
    }

    /**
     * Toca a mídia começando em {@code startMillis} (0 = do início).
     *
     * <p>O ponto inicial vai como opção {@code :start-time} da mídia — o VLC já
     * pede ao relay o trecho a partir do ponto, sem decodificar o anterior. Em
     * raros casos o VLC encerra a mídia logo ao abrir com essa opção; nesse
     * caso o chamador repete com {@code startBySeek = true} (o VLC abre do 0 e
     * é posicionado em {@code startMillis} assim que o vídeo começa).</p>
     *
     * <p>O VLC não fala com a internet: ou toca um arquivo local, ou um
     * endereço do relay ({@code 127.0.0.1}) que o próprio app alimenta.</p>
     */
    public boolean play(PlaybackSource source, int volume, long startMillis, boolean startBySeek) {
        if (released) {
            return false;
        }
        this.desiredVolume = clamp(volume);
        // Mídia nova: o fade do fim ainda não começou (o volume volta ao cheio).
        this.lengthMillis = 0;
        this.fadeFactor = 1.0;
        this.fading = false;
        this.manualFade = false;
        this.stopRequested = false;
        this.deferredSeekTarget = startMillis > 0 && startBySeek ? startMillis : -1;
        List<String> startOptions = startMillis > 0 && !startBySeek
                ? List.of(String.format(java.util.Locale.ROOT, ":start-time=%.3f", startMillis / 1000.0))
                : List.of();
        boolean ok;
        if (source.local()) {
            List<String> options = baseOptions(LOCAL_CACHING);
            options.addAll(startOptions);
            ok = player.media().play(source.localFile().toAbsolutePath().toString(), options.toArray(String[]::new));
        } else if (source.hasAudio()) {
            // Vídeo e áudio em faixas separadas (DASH), ambas servidas pelo
            // relay local. O áudio entra como "slave" da mídia
            // (libvlc_media_add_slave), o mecanismo suportado pelo VLC 3 — a
            // opção textual :input-slave não funciona em todas as plataformas.
            List<String> options = baseOptions(RELAY_CACHING, RELAY_AUDIO_CACHING);
            options.addAll(startOptions);
            ok = player.media().prepare(source.mediaUrl(), options.toArray(String[]::new));
            if (ok) {
                if (!silent) {
                    player.media().addSlave(MediaSlaveType.AUDIO, source.audioUrl(), true);
                }
                player.controls().play();
            }
        } else {
            // Faixa única servida pelo relay local.
            List<String> options = baseOptions(RELAY_CACHING);
            options.addAll(startOptions);
            ok = player.media().play(source.mediaUrl(), options.toArray(String[]::new));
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
            player.audio().setVolume(effectiveVolume());
            player.audio().setMute(desiredMute);
        } catch (RuntimeException ignored) {
        }
    }

    /** Volume que o player deve estar usando agora: o desejado, já com o fade do fim. */
    private int effectiveVolume() {
        return FadeOut.volume(desiredVolume, fadeFactor);
    }

    /**
     * Fade-out do fim do vídeo. O aviso de tempo do VLC chega a cada ~250 ms —
     * grosso demais para um fade suave —, então aqui o fade só é armado e quem
     * desce o volume é {@link #runFade()}, em passos de 40 ms lendo a posição.
     */
    private void updateFade(long newTime) {
        if (silent || released || fading || manualFade || FadeOut.defaultMillis() <= 0) {
            return;
        }
        long len = lengthMillis;
        if (len <= 0) {
            return;
        }
        long span = FadeOut.span(len, FadeOut.defaultMillis());
        if (newTime >= len - span - 250 && newTime < len) {
            fading = true;
            br.com.palco.core.Diag.log("play", "Fade-out do fim (" + name + "): volume e imagem caem nos últimos " + span + " ms");
            Thread.ofVirtual().name("palco-fade-" + name).start(this::runFade);
        }
    }

    /**
     * Desce o volume (e só o volume: a imagem é escurecida pelas telas) até o
     * fim da mídia, em passos de 40 ms. Sai quando a mídia termina, quando o
     * player para/sai do estado de reprodução ou quando o operador volta para
     * antes do trecho final (aí o volume volta ao cheio e o próximo aviso de
     * tempo arma o fade outra vez).
     */
    private void runFade() {
        long lastT = 0;
        try {
            while (!released && !manualFade) {
                long len = lengthMillis;
                if (len <= 0) {
                    break;
                }
                long t = Math.max(0, player.status().time());
                if (t > 0) {
                    lastT = t;
                } else {
                    t = lastT;
                }
                double f = FadeOut.factor(t, len, FadeOut.defaultMillis());
                if (Math.abs(f - fadeFactor) >= 0.005) {
                    fadeFactor = f;
                    applyAudio();
                }
                if (t >= len - 60) {
                    fadeFactor = 0.0;
                    applyAudio();
                    br.com.palco.core.Diag.log("play", "Fade-out concluído (" + name + "): volume " + desiredVolume + " -> 0");
                    break;
                }
                long span = FadeOut.span(len, FadeOut.defaultMillis());
                if (f >= 1.0 && t < len - span - 250) {
                    fading = false;
                    break;
                }
                State state = player.status().state();
                if (state != State.PLAYING && state != State.PAUSED) {
                    // Fim da mídia (o VLC zera a posição ao terminar): o fade vai até o zero.
                    if (!stopRequested && t >= len - span - 100 && fadeFactor > 0.0) {
                        fadeFactor = 0.0;
                        applyAudio();
                        br.com.palco.core.Diag.log("play", "Fade-out concluído (" + name + "): volume " + desiredVolume + " -> 0");
                    }
                    break;
                }
                Thread.sleep(40);
            }
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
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
            if (player.audio().volume() != effectiveVolume() || player.audio().isMute() != desiredMute) {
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
        stopRequested = true;
        if (!released) {
            player.controls().stop();
        }
    }

    /** O operador mandou parar (e não é o fim natural da mídia). */
    public boolean isStopRequested() {
        return stopRequested;
    }

    /**
     * Para a reprodução sem bloquear quem chamou. O stop do VLC espera a thread
     * de entrada terminar — num stream de rede travado isso pode levar vários
     * segundos, então nunca deve rodar na thread da interface (era o que
     * congelava o app ao trocar de vídeo ou ao fechar a prévia/o show).
     */
    public void stopAsync() {
        stopRequested = true;
        if (released) {
            return;
        }
        try {
            closer.execute(() -> {
                try {
                    player.controls().stop();
                } catch (RuntimeException ignored) {
                }
            });
        } catch (RejectedExecutionException ignored) {
        }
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

    /**
     * Fade-out do volume pedido pelo operador (ex.: botão "Encerrar show"):
     * desce o som até zero em {@code millis}, sem depender da posição do vídeo
     * (a imagem é escurecida por quem chamou). Depois disso o player é parado
     * e liberado por quem pediu o fade.
     */
    public void fadeOutVolume(long millis) {
        if (silent || released || millis <= 0) {
            return;
        }
        manualFade = true;
        long steps = Math.max(1, millis / 40);
        Thread.ofVirtual().name("palco-fade-stop-" + name).start(() -> {
            for (long i = 1; i <= steps && !released; i++) {
                fadeFactor = Math.max(0.0, 1.0 - (double) i / (double) steps);
                applyAudio();
                try {
                    Thread.sleep(40);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        });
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
        closer.shutdownNow();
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
            // O stop (e o que já tiver sido pedido por stopAsync) roda primeiro,
            // na fila única; só depois o player é liberado.
            try {
                closer.submit(() -> {
                    try {
                        player.controls().stop();
                    } catch (RuntimeException ignored) {
                    }
                }).get(15, TimeUnit.SECONDS);
            } catch (Exception ignored) {
            }
            closer.shutdown();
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
