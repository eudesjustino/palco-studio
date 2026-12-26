package br.com.palco.search;

import br.com.palco.domain.Video;

import java.util.List;

public interface SearchProvider {
    default String name() {
        return "YouTube";
    }

    /**
     * Busca vídeos no provedor.
     *
     * @param query      termo pesquisado
     * @param startIndex posição inicial (1 = primeiro resultado)
     * @param limit      quantidade de resultados desta página
     */
    List<Video> search(String query, int startIndex, int limit) throws SearchException;

    /**
     * Versão paginada: além dos vídeos, informa se o provedor ainda tem mais
     * resultados depois desta página.
     */
    default SearchPage searchPage(String query, int startIndex, int limit) throws SearchException {
        List<Video> videos = search(query, startIndex, limit);
        return new SearchPage(videos, videos.size() >= Math.max(1, limit));
    }
}
