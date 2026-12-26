package br.com.palco.media;

/**
 * Calcula até onde o vídeo já foi carregado (em milissegundos) a partir dos
 * bytes que o VLC já leu do arquivo/stream.
 *
 * <p>O contador de bytes lidos do VLC é acumulado desde o início da mídia e
 * <b>não</b> zera quando o operador avança ou volta: por isso o cálculo parte
 * da posição onde a leitura atual começou ({@code sessionStartMs}) e desconta
 * os bytes lidos até ali ({@code baseBytes}). Sem isso, depois de um avanço o
 * trecho carregado apareceria atrás do ponteiro e a barra não deixaria
 * avançar mais.</p>
 */
final class BufferTracker {
    private long totalBytes;
    private long sessionStartMs;
    private long baseBytes = -1;
    private long bufferedMs;

    /** Novo vídeo/stream: a leitura começa do zero. */
    void start(long totalBytes) {
        this.totalBytes = Math.max(0, totalBytes);
        this.sessionStartMs = 0;
        this.baseBytes = totalBytes > 0 ? 0 : -1;
        this.bufferedMs = 0;
    }

    /** Nada tocando. */
    void reset() {
        start(0);
    }

    /**
     * A reprodução saltou para {@code targetMs}; a leitura recomeça dali.
     * O trecho já conhecido à frente do novo ponto é preservado.
     */
    void onSeek(long targetMs, long readBytesNow) {
        long target = Math.max(0, targetMs);
        this.sessionStartMs = target;
        this.baseBytes = readBytesNow >= 0 ? readBytesNow : -1;
        this.bufferedMs = Math.max(target, bufferedMs);
    }

    /**
     * @param timeMs    posição atual da reprodução (ms)
     * @param lengthMs  duração total (ms)
     * @param readBytes bytes já lidos pelo VLC (-1 se indisponível)
     * @return fim do trecho carregado (ms), entre a posição atual e a duração
     */
    long update(long timeMs, long lengthMs, long readBytes) {
        if (lengthMs <= 0) {
            return 0;
        }
        if (totalBytes <= 0 || readBytes < 0) {
            // Tamanho desconhecido (arquivo local, link sem clen) ou sem
            // estatística: libera a barra inteira.
            return lengthMs;
        }
        if (baseBytes < 0) {
            baseBytes = readBytes;
        }
        long read = Math.max(0, readBytes - baseBytes);
        double fraction = Math.min(1.0, (double) read / (double) totalBytes);
        long end = sessionStartMs + Math.round(fraction * lengthMs);
        end = Math.min(lengthMs, Math.max(end, timeMs));
        bufferedMs = Math.max(bufferedMs, end);
        return Math.min(bufferedMs, lengthMs);
    }
}
