package br.com.palco.media;

import br.com.palco.domain.Video;

public interface StreamResolver {
    ResolvedStream resolve(Video video) throws StreamResolutionException;

    /**
     * Resolve numa variação "mais compatível" (ex.: um único arquivo MP4 H.264),
     * para quando o player recusa o stream devolvido por {@link #resolve}.
     * Implementações podem devolver o mesmo de {@code resolve}.
     */
    default ResolvedStream resolveCompatible(Video video) throws StreamResolutionException {
        return resolve(video);
    }

    /** Pré-carrega a resolução em segundo plano; implementações podem ignorar. */
    default void prefetch(Video video) {
    }

    /** Descarta o que estiver em cache para o vídeo (URLs expiradas, por exemplo). */
    default void invalidate(String videoId) {
    }
}
