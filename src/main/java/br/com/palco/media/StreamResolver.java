package br.com.palco.media;

import br.com.palco.domain.Video;

import java.util.function.BooleanSupplier;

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

    /**
     * Igual a {@link #resolve(Video)}, mas pode ser descartada: quando
     * {@code cancelled} devolver {@code true} (outro vídeo foi pedido), o
     * trabalho em andamento é interrompido e {@code ProcessRunner.CancelledException}
     * é lançada. Implementações que não cancelam simplesmente resolvem.
     */
    default ResolvedStream resolve(Video video, BooleanSupplier cancelled) throws StreamResolutionException {
        return resolve(video);
    }

    /** Igual a {@link #resolveCompatible(Video)}, cancelável. */
    default ResolvedStream resolveCompatible(Video video, BooleanSupplier cancelled) throws StreamResolutionException {
        return resolveCompatible(video);
    }

    /**
     * Versão do vídeo limitada a {@code maxHeight} pixels de altura (qualidade
     * adaptativa: quando a rede não acompanha, o show desce para 720p/480p/360p
     * mantendo a posição). Implementações que não variam a qualidade devolvem o
     * stream padrão.
     */
    default ResolvedStream resolveQuality(Video video, int maxHeight, BooleanSupplier cancelled)
            throws StreamResolutionException {
        return resolve(video, cancelled);
    }

    /**
     * Igual a {@link #resolveQuality(Video, int, BooleanSupplier)}, mas com um
     * plano de acesso ao link: renovar os cookies do navegador e/ou pedir outro
     * cliente do YouTube ({@code --extractor-args youtube:player_client=…}).
     * É o que o Palco usa quando o servidor de vídeo recusa o link (HTTP 403/410).
     * Implementações que não têm esses recursos ignoram o plano.
     */
    default ResolvedStream resolveQuality(Video video, int maxHeight, BooleanSupplier cancelled, AccessPlan plan)
            throws StreamResolutionException {
        return resolveQuality(video, maxHeight, cancelled);
    }

    /** Igual a {@link #resolveCompatible(Video, BooleanSupplier)}, com o plano de acesso ao link. */
    default ResolvedStream resolveCompatible(Video video, BooleanSupplier cancelled, AccessPlan plan)
            throws StreamResolutionException {
        return resolveCompatible(video, cancelled);
    }

    /** Pré-carrega a resolução em segundo plano; implementações podem ignorar. */
    default void prefetch(Video video) {
    }

    /** Descarta o que estiver em cache para o vídeo (URLs expiradas, por exemplo). */
    default void invalidate(String videoId) {
    }

    /**
     * A detecção do runtime de JavaScript usado pelo yt-dlp já terminou?
     * Quem chama o resolvedor em segundo plano (pré-carga da fila) pode esperar
     * por isto para a primeira resolução já sair com o runtime.
     */
    default boolean jsRuntimeReady() {
        return true;
    }
}
