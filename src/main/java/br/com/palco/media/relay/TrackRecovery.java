package br.com.palco.media.relay;

import br.com.palco.media.ResolvedStream;

/**
 * Como uma faixa do relay pede endereços novos para o MESMO vídeo quando o
 * servidor recusa o link no meio da reprodução (URL expirada, 403/410) e não
 * há mais endereços alternativos guardados.
 *
 * <p>Quem implementa (o {@code PlaybackService}) resolve o vídeo de novo no
 * mesmo perfil de formato, ignorando o cache de URLs. A faixa continua do
 * ponto exato onde parou; o VLC não percebe a troca.</p>
 */
@FunctionalInterface
public interface TrackRecovery {
    ResolvedStream refresh() throws Exception;
}
