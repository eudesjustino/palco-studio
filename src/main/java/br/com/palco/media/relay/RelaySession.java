package br.com.palco.media.relay;

import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Uma mídia aberta no {@link MediaRelay}: a faixa de vídeo e, quando o
 * yt-dlp entrega vídeo e áudio separados (DASH), a faixa de áudio. Cada uma
 * vira um endereço local que o VLC abre como se fosse um arquivo comum.
 */
public final class RelaySession implements AutoCloseable {
    /** Bytes de vídeo que precisam existir para o VLC começar a tocar. */
    public static final long FIRST_VIDEO_BYTES = 128 * 1024;
    /** Bytes de áudio que precisam existir para o escravo de áudio começar junto. */
    public static final long FIRST_AUDIO_BYTES = 48 * 1024;

    private final String id;
    private final RelayTrack video;
    private final RelayTrack audio;
    private final String videoUrl;
    private final String audioUrl;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Runnable onClose;
    /** Chave do stream (vídeo@altura) e onde guardar o buffer ao fechar; null = não guarda. */
    private final String cacheKey;
    private final BufferStore buffers;
    /** Cache local (Fase C): quando presente, é ele quem guarda o buffer ao fechar. */
    private final br.com.palco.cache.MediaCache.Lease lease;

    RelaySession(String id, String videoUrl, RelayTrack video, String audioUrl, RelayTrack audio, Runnable onClose) {
        this(id, videoUrl, video, audioUrl, audio, onClose, null, null);
    }

    RelaySession(String id, String videoUrl, RelayTrack video, String audioUrl, RelayTrack audio, Runnable onClose,
                 String cacheKey, BufferStore buffers) {
        this(id, videoUrl, video, audioUrl, audio, onClose, cacheKey, buffers, null);
    }

    RelaySession(String id, String videoUrl, RelayTrack video, String audioUrl, RelayTrack audio, Runnable onClose,
                 String cacheKey, BufferStore buffers, br.com.palco.cache.MediaCache.Lease lease) {
        this.lease = lease;
        this.id = id;
        this.video = video;
        this.audio = audio;
        this.videoUrl = videoUrl;
        this.audioUrl = audioUrl;
        this.onClose = onClose;
        this.cacheKey = cacheKey;
        this.buffers = buffers;
    }

    RelayTrack videoTrack() {
        return video;
    }

    RelayTrack audioTrack() {
        return audio;
    }

    /** URL local do vídeo (ou do arquivo único, quando não há faixa de áudio separada). */
    public String videoUrl() {
        return videoUrl;
    }

    /** URL local do áudio (DASH), ou {@code null} quando o stream é um arquivo único. */
    public String audioUrl() {
        return audioUrl;
    }

    public boolean hasAudio() {
        return audio != null;
    }

    /**
     * Espera os primeiros bytes das faixas (vídeo e áudio) chegarem ao cache.
     * Devolve {@code true} quando o VLC já tem o que precisa para começar.
     */
    public boolean awaitReady(long timeoutMs) {
        long deadline = System.currentTimeMillis() + Math.max(0, timeoutMs);
        if (!video.awaitReady(FIRST_VIDEO_BYTES, timeoutMs)) {
            return false;
        }
        if (audio != null) {
            // O áudio é esperado, mas não atrasa o início: se ainda não chegou,
            // o VLC fica aguardando no endereço local até os bytes chegarem.
            long left = Math.max(0, Math.min(250, deadline - System.currentTimeMillis()));
            audio.awaitReady(FIRST_AUDIO_BYTES, left);
            String audioError = audio.error();
            if (audioError != null && audio.position() == 0) {
                return false;
            }
        }
        return true;
    }

    /**
     * Bytes de vídeo já baixados (posição absoluta no arquivo do upstream),
     * usado pela barra de buffer da interface.
     */
    public long downloadedBytes() {
        return video.position();
    }

    /** Tamanho total do vídeo em bytes, ou 0 se o servidor não informou. */
    public long totalBytes() {
        long t = video.total();
        return Math.max(0, t);
    }

    /**
     * Velocidade de download medida na faixa de vídeo (bytes/s). Usada pela
     * qualidade adaptativa: se a rede não entrega o suficiente para o tempo
     * real do vídeo, o show desce para uma qualidade menor mantendo a posição.
     */
    public double videoSpeedBps() {
        return video.speedBps();
    }

    /** Bytes de vídeo já baixados à frente do ponto entregue ao VLC (buffer à frente). */
    public long videoAheadBytes() {
        return video.aheadBytes();
    }

    /** Primeiro erro fatal do upstream (link recusado, conexão perdida), ou {@code null}. */
    public String error() {
        String e = video.error();
        if (e != null) {
            return e;
        }
        return audio != null ? audio.error() : null;
    }

    /**
     * Offset aproximado (em bytes do vídeo) correspondente a um instante,
     * para a barra de buffer continuar coerente depois de um seek.
     */
    public long offsetForTime(long millis, long lengthMillis) {
        long total = totalBytes();
        if (total > 0 && lengthMillis > 0 && millis >= 0) {
            double frac = Math.min(1.0, (double) millis / (double) lengthMillis);
            return (long) (frac * total);
        }
        return downloadedBytes();
    }

    /** Texto curto para os logs: "vídeo 640 KB/12,3 MB, áudio 96 KB/1,2 MB". */
    public String describe() {
        StringBuilder sb = new StringBuilder(video.describe());
        if (audio != null) {
            sb.append(", ").append(audio.describe());
        }
        return sb.toString();
    }

    /** Fecha a sessão em segundo plano (não bloqueia a thread da interface). */
    public void closeAsync() {
        if (closed.get()) {
            return;
        }
        Thread.ofVirtual().name("palco-relay-close-" + id).start(this::close);
    }

    /**
     * Passa a sessão para outro dono sem fechá-la: quem pede endereços novos
     * (link expirado no meio da reprodução) passa a ser o {@code recovery}
     * informado. Usado quando o show assume o stream que a prévia já está
     * tocando — mesma sessão do relay, mesmo buffer, nenhum download novo.
     */
    public void adoptRecovery(TrackRecovery recovery) {
        video.setRecovery(recovery);
        if (audio != null) {
            audio.setRecovery(recovery);
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        try {
            preserve(video, "v");
        } finally {
            if (audio != null) {
                try {
                    preserve(audio, "a");
                } catch (RuntimeException ignored) {
                }
            }
            if (lease != null) {
                try {
                    lease.release();
                } catch (RuntimeException ignored) {
                }
            }
            onClose.run();
        }
    }

    /**
     * Fecha a faixa e, se ela for um prefixo do vídeo desde o byte 0 (o caso
     * normal: tocou do início), entrega o arquivo ao {@link BufferStore} em vez
     * de apagá-lo — o vídeo que continua na Fila toca de novo sem baixar tudo.
     * Depois de um seek para fora do trecho baixado o arquivo começa no meio,
     * então não serve de prefixo e é descartado como antes.
     */
    private void preserve(RelayTrack track, String kind) {
        if (lease != null) {
            // Cache local: o que a sessão baixou desde o byte 0 volta para o
            // cache (completo ou não). Um erro no meio não invalida os bytes
            // já baixados; um seek para fora do começo, sim.
            if (track.baseOffset() != 0 || track.buffered() <= 0) {
                track.close();
                return;
            }
            track.close(true);
            lease.put(kind, track.file(), track.total());
            br.com.palco.core.Diag.log("relay", "cache local: " + lease.key() + " (" + kind + ") guardado com "
                    + (track.buffered() / 1024) + " KB");
            return;
        }
        boolean keep = buffers != null && cacheKey != null
                && track.baseOffset() == 0 && track.buffered() > 0 && track.error() == null;
        if (!keep) {
            track.close();
            return;
        }
        track.close(true);
        boolean stored = buffers.put(cacheKey, kind, track.file(), track.total());
        if (stored) {
            br.com.palco.core.Diag.log("relay", "buffer guardado de " + cacheKey + " (" + kind + "): "
                    + (track.buffered() / 1024) + " KB");
        } else {
            try {
                java.nio.file.Files.deleteIfExists(track.file());
            } catch (java.io.IOException ignored) {
            }
        }
    }

    @Override
    public String toString() {
        return String.format(Locale.ROOT, "RelaySession[%s %s]", id, describe());
    }
}
