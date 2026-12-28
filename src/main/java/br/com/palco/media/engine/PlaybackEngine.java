package br.com.palco.media.engine;

import br.com.palco.media.PlaybackSource;

/**
 * Contrato único de um motor de reprodução do Palco Studio.
 *
 * <p>O aplicativo (prévia, tela do show, "Ao vivo"/espelho) só fala com esta
 * interface. Hoje existem duas implementações:</p>
 *
 * <ul>
 *   <li>{@link br.com.palco.media.engine.mpv.MpvPlayerSession} — libmpv (motor
 *       de produção);</li>
 *   <li>{@link br.com.palco.media.PlayerSession} — VLC via vlcj (reserva).</li>
 * </ul>
 *
 * <p>Os dois entregam os quadros já decodificados em BGRA para um
 * {@link br.com.palco.media.LiveFrames}, então a tela do show e a aba "Ao
 * vivo" continuam mostrando exatamente o mesmo quadro, sem segundo player.</p>
 *
 * <p>Todos os métodos são seguros para chamar de qualquer thread: comandos
 * (pausa, busca, volume) são enfileirados para o motor e nunca bloqueiam a
 * thread da interface.</p>
 */
public interface PlaybackEngine {

    /** Eventos do motor. As implementações podem acrescentar métodos; todos têm padrão vazio. */
    interface Listener {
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

    /** Identificador curto do motor: {@code "mpv"} ou {@code "vlc"}. */
    String engineName();

    /** Descrição legível do motor e da biblioteca em uso (ex.: {@code "libmpv (mpv 0.37.0)"}). */
    String engineVersion();

    /** Toca a mídia do início. */
    boolean play(PlaybackSource source, int volume);

    /** Toca a mídia começando em {@code startMillis} (0 = do início). */
    boolean play(PlaybackSource source, int volume, long startMillis);

    /**
     * Toca a mídia começando em {@code startMillis}. Com {@code startBySeek = true}
     * o motor abre do zero e salta para o ponto assim que a mídia começa (usado
     * quando o salto na abertura não funciona).
     */
    boolean play(PlaybackSource source, int volume, long startMillis, boolean startBySeek);

    /**
     * Player armado: carrega a mídia já pausada no primeiro quadro, sem som,
     * para o clique ser só {@link #resume()} (sem recarregar nem resolver de
     * novo). Devolve {@code false} quando o motor não sabe armar — aí o clique
     * segue o caminho normal.
     */
    default boolean cue(PlaybackSource source, int volume) {
        return false;
    }

    /** Despausa (e devolve o som) a mídia armada com {@link #cue}. */
    default boolean resume() {
        return false;
    }

    void togglePause();

    void pause();

    void stop();

    /** O operador mandou parar (e não é o fim natural da mídia). */
    boolean isStopRequested();

    /** Para a reprodução sem bloquear quem chamou. */
    void stopAsync();

    void seek(long millis);

    /**
     * Bytes já lidos do arquivo/stream atual (0 se ainda não há leitura; -1
     * quando a estatística não está disponível). Usado pela barra de progresso
     * para desenhar o trecho já carregado.
     */
    long readBytes();

    void setVolume(int volume);

    /** Fade-out do volume pedido pelo operador (ex.: "Encerrar show"). */
    void fadeOutVolume(long millis);

    int volume();

    void setMute(boolean mute);

    boolean isMuted();

    boolean isPlaying();

    boolean isPaused();

    long time();

    long length();

    void release();

    /** Libera o motor em segundo plano; devolve a thread que faz a liberação. */
    Thread releaseAsync();
}
