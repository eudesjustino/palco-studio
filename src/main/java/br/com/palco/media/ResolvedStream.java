package br.com.palco.media;

import java.nio.file.Path;

/**
 * Stream pronto para o VLC. Pode ser remoto (URLs resolvedoras do yt-dlp) ou
 * local (arquivo já baixado, que tem prioridade).
 *
 * <p>{@code totalBytes} é o tamanho do arquivo informado pelo YouTube na
 * própria URL (parâmetro {@code clen}); permite mostrar quanto do vídeo já foi
 * carregado. Zero quando desconhecido (arquivo local ou link sem tamanho).</p>
 */
public record ResolvedStream(String mediaUrl, String audioUrl, Path localFile, String title, long totalBytes) {
    public boolean local() {
        return localFile != null;
    }

    public boolean hasTotalBytes() {
        return totalBytes > 0;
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
