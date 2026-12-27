package br.com.palco.media;

import java.nio.file.Path;
import java.util.List;

/**
 * Stream pronto para o VLC. Pode ser remoto (URLs resolvedoras do yt-dlp) ou
 * local (arquivo já baixado, que tem prioridade).
 *
 * <p>{@code totalBytes} é o tamanho do arquivo informado pelo YouTube na
 * própria URL (parâmetro {@code clen}); permite mostrar quanto do vídeo já foi
 * carregado. Zero quando desconhecido (arquivo local ou link sem tamanho).</p>
 *
 * <p>{@code cacheKey} identifica o formato resolvido (vídeo + altura + perfil)
 * para o relay reaproveitar os primeiros bytes que já foram pré-carregados em
 * disco. {@code mediaAlternates}/{@code audioAlternates} são outros endereços
 * para o MESMO formato (outro servidor/contêiner na mesma altura): o relay
 * troca para eles se o principal for recusado, sem trocar de formato.</p>
 */
public record ResolvedStream(String mediaUrl, String audioUrl, Path localFile, String title, long totalBytes,
                             String cacheKey, List<String> mediaAlternates, List<String> audioAlternates) {

    public ResolvedStream {
        mediaAlternates = mediaAlternates == null ? List.of() : List.copyOf(mediaAlternates);
        audioAlternates = audioAlternates == null ? List.of() : List.copyOf(audioAlternates);
    }

    /** Construtor das informações básicas (sem chave de pré-carga nem endereços alternativos). */
    public ResolvedStream(String mediaUrl, String audioUrl, Path localFile, String title, long totalBytes) {
        this(mediaUrl, audioUrl, localFile, title, totalBytes, null, List.of(), List.of());
    }

    public boolean local() {
        return localFile != null;
    }

    public boolean hasTotalBytes() {
        return totalBytes > 0;
    }

    /** {@code true} quando o áudio vem numa faixa separada (DASH) e não junto do vídeo. */
    public boolean hasAudio() {
        return audioUrl != null && !audioUrl.isBlank();
    }

    public ResolvedStream withCacheKey(String key) {
        return new ResolvedStream(mediaUrl, audioUrl, localFile, title, totalBytes, key, mediaAlternates, audioAlternates);
    }

    public ResolvedStream withAlternates(List<String> media, List<String> audio) {
        return new ResolvedStream(mediaUrl, audioUrl, localFile, title, totalBytes, cacheKey, media, audio);
    }

    public static ResolvedStream local(Path file, String title) {
        return new ResolvedStream(null, null, file, title, 0);
    }

    public static ResolvedStream remote(String mediaUrl, String audioUrl, String title) {
        return remote(mediaUrl, audioUrl, title, 0);
    }

    public static ResolvedStream remote(String mediaUrl, String audioUrl, String title, long totalBytes) {
        return new ResolvedStream(mediaUrl, audioUrl, null, title, Math.max(0, totalBytes));
    }
}
