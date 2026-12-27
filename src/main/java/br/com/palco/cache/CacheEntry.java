package br.com.palco.cache;

/**
 * Uma entrada do manifesto do cache local (Fase C): o que o Palco já tem em
 * disco de um formato de vídeo ({@code chave} = {@code videoId@altura}).
 *
 * <p>É um {@code record} imutável: o {@link MediaCache} troca a entrada
 * inteira a cada mudança (bytes baixados, uso, prioridade) e grava o manifesto
 * no disco. Os bytes de vídeo e áudio DASH são contados separadamente porque o
 * relay local usa as duas faixas em arquivos distintos.</p>
 */
public record CacheEntry(
        String key,
        String videoId,
        String title,
        String quality,
        long videoBytes,
        long audioBytes,
        long totalVideoBytes,
        long totalAudioBytes,
        boolean hasAudio,
        boolean complete,
        int priority,
        long addedAt,
        long lastUsedAt,
        int hits) {

    public CacheEntry {
        key = key == null ? "" : key;
        videoId = videoId == null ? "" : videoId;
        title = title == null ? "" : title;
        quality = quality == null ? "" : quality;
        videoBytes = Math.max(0, videoBytes);
        audioBytes = Math.max(0, audioBytes);
        totalVideoBytes = Math.max(0, totalVideoBytes);
        totalAudioBytes = Math.max(0, totalAudioBytes);
        hits = Math.max(0, hits);
    }

    /** Bytes ocupados no disco por esta entrada (vídeo + áudio). */
    public long bytes() {
        return videoBytes + audioBytes;
    }

    /** Tem alguma coisa guardada, mas ainda não o vídeo inteiro. */
    public boolean partial() {
        return bytes() > 0 && !complete;
    }

    /** Fração do vídeo já guardada (0 a 1), para a barra de uso da Administração. */
    public double progress() {
        if (complete) {
            return 1.0;
        }
        if (totalVideoBytes <= 0) {
            return 0.0;
        }
        return Math.min(1.0, (double) videoBytes / (double) totalVideoBytes);
    }

    public CacheEntry withBytes(long video, long audio) {
        return new CacheEntry(key, videoId, title, quality, video, audio, totalVideoBytes, totalAudioBytes,
                hasAudio, complete, priority, addedAt, lastUsedAt, hits);
    }

    public CacheEntry withTotals(long videoTotal, long audioTotal, boolean audio) {
        return new CacheEntry(key, videoId, title, quality, videoBytes, audioBytes, videoTotal, audioTotal,
                audio, complete, priority, addedAt, lastUsedAt, hits);
    }

    public CacheEntry withMeta(String id, String titulo, String qual) {
        return new CacheEntry(key, id, titulo, qual, videoBytes, audioBytes, totalVideoBytes, totalAudioBytes,
                hasAudio, complete, priority, addedAt, lastUsedAt, hits);
    }

    public CacheEntry withComplete(boolean done) {
        return new CacheEntry(key, videoId, title, quality, videoBytes, audioBytes, totalVideoBytes, totalAudioBytes,
                hasAudio, done, priority, addedAt, lastUsedAt, hits);
    }

    public CacheEntry withPriority(int value) {
        return new CacheEntry(key, videoId, title, quality, videoBytes, audioBytes, totalVideoBytes, totalAudioBytes,
                hasAudio, complete, value, addedAt, lastUsedAt, hits);
    }

    /** Registra o uso (o vídeo abriu no relay): sobe na ordem de "usado por último". */
    public CacheEntry used(long now) {
        return new CacheEntry(key, videoId, title, quality, videoBytes, audioBytes, totalVideoBytes, totalAudioBytes,
                hasAudio, complete, priority, addedAt, now, hits + 1);
    }
}
