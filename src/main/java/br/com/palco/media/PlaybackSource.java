package br.com.palco.media;

import java.nio.file.Path;

/**
 * O que o VLC vai tocar: um arquivo local (vídeo já baixado) ou um endereço
 * local entregue pelo relay do Palco ({@code http://127.0.0.1:.../r/<id>/v}),
 * com uma faixa de áudio separada quando o stream é DASH.
 *
 * <p>O VLC nunca recebe um endereço da internet: quem fala com o YouTube é o
 * relay local (ver {@code br.com.palco.media.relay.MediaRelay}), o que deixa o
 * início imediato (primeiros bytes do buffer) e a reprodução estável.</p>
 */
public record PlaybackSource(String mediaUrl, String audioUrl, Path localFile, long totalBytes) {
    public boolean local() {
        return localFile != null;
    }

    public boolean hasAudio() {
        return audioUrl != null && !audioUrl.isBlank();
    }

    public static PlaybackSource local(Path file) {
        return new PlaybackSource(null, null, file, 0);
    }

    public static PlaybackSource online(String mediaUrl, String audioUrl, long totalBytes) {
        return new PlaybackSource(mediaUrl, audioUrl == null || audioUrl.isBlank() ? null : audioUrl, null,
                Math.max(0, totalBytes));
    }
}
