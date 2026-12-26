package br.com.palco.search;

import br.com.palco.domain.Video;

import java.util.List;

/**
 * Uma página de resultados da busca, com a indicação de se ainda há mais
 * páginas disponíveis no provedor.
 */
public record SearchPage(List<Video> videos, boolean hasMore) {
    public SearchPage {
        videos = videos == null ? List.of() : List.copyOf(videos);
    }
}
