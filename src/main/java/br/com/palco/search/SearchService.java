package br.com.palco.search;

import br.com.palco.core.AppSettings;
import br.com.palco.domain.SearchOutcome;
import br.com.palco.domain.Video;

import java.util.List;
import java.util.function.Supplier;

/**
 * Consulta o YouTube diretamente e devolve uma página de vídeos na mesma ordem
 * da pesquisa do próprio YouTube.
 */
public final class SearchService {
    private final SearchProvider provider;
    private final Supplier<AppSettings> settings;

    public SearchService(SearchProvider provider, Supplier<AppSettings> settings) {
        this.provider = provider;
        this.settings = settings;
    }

    public SearchOutcome search(String query, int page) {
        String trimmed = query == null ? "" : query.trim();
        if (trimmed.isEmpty()) {
            throw new SearchException("Digite um termo para pesquisar.");
        }
        int pageSize = Math.max(1, settings.get().searchLimit);
        int currentPage = Math.max(1, page);
        int startIndex = (currentPage - 1) * pageSize + 1;
        long started = System.nanoTime();
        SearchPage pageResult = provider.searchPage(trimmed, startIndex, pageSize);
        List<Video> results = pageResult.videos();
        long elapsedMs = (System.nanoTime() - started) / 1_000_000L;
        return new SearchOutcome(trimmed, results, currentPage, pageSize, pageResult.hasMore(), elapsedMs, provider.name());
    }
}
