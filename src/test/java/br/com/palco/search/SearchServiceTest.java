package br.com.palco.search;

import br.com.palco.core.AppSettings;
import br.com.palco.domain.SearchOutcome;
import br.com.palco.domain.Video;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SearchServiceTest {

    private static Video video(int n) {
        return new Video("id" + n, "Vídeo " + n, "Canal", 120, 1000L,
                "https://i.ytimg.com/vi/id" + n + "/mqdefault.jpg",
                "https://www.youtube.com/watch?v=id" + n, false);
    }

    @Test
    void primeiraPaginaComecaNoPrimeiroResultado() {
        AppSettings settings = new AppSettings();
        settings.searchLimit = 20;
        List<int[]> calls = new ArrayList<>();
        SearchProvider provider = (query, start, limit) -> {
            calls.add(new int[]{start, limit});
            List<Video> videos = new ArrayList<>();
            for (int i = 0; i < limit; i++) {
                videos.add(video(start + i));
            }
            return videos;
        };
        SearchService service = new SearchService(provider, () -> settings);
        SearchOutcome outcome = service.search("  louvor  ", 1);
        assertEquals("louvor", outcome.query());
        assertEquals(1, outcome.page());
        assertEquals(20, outcome.results().size());
        assertTrue(outcome.hasMore());
        assertEquals(1, calls.get(0)[0]);
        assertEquals(20, calls.get(0)[1]);
    }

    @Test
    void segundaPaginaPedePosicao21() {
        AppSettings settings = new AppSettings();
        settings.searchLimit = 20;
        List<int[]> calls = new ArrayList<>();
        SearchProvider provider = (query, start, limit) -> {
            calls.add(new int[]{start, limit});
            return List.of(video(start), video(start + 1));
        };
        SearchService service = new SearchService(provider, () -> settings);
        SearchOutcome outcome = service.search("louvor", 2);
        assertEquals(2, outcome.page());
        assertEquals(21, calls.get(0)[0]);
        assertEquals(20, calls.get(0)[1]);
        assertEquals("id21", outcome.results().get(0).id);
        assertFalse(outcome.hasMore(), "menos resultados que o tamanho da página = última página");
    }

    @Test
    void rejeitaConsultaVazia() {
        SearchService service = new SearchService((q, s, l) -> List.of(), AppSettings::new);
        assertThrows(SearchException.class, () -> service.search("   ", 1));
    }
}
