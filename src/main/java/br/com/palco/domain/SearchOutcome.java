package br.com.palco.domain;

import java.util.List;

/**
 * Página de resultados de uma busca feita diretamente no YouTube.
 */
public record SearchOutcome(
        String query,
        List<Video> results,
        int page,
        int pageSize,
        boolean hasMore,
        long elapsedMs,
        String provider
) {
}
