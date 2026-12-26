package br.com.palco.search;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class InnerTubeSearchProviderTest {

    @Test
    void leDuracaoNoFormatoDoYoutube() {
        assertEquals(348, InnerTubeSearchProvider.parseDuration("5:48"));
        assertEquals(3723, InnerTubeSearchProvider.parseDuration("1:02:03"));
        assertEquals(-1, InnerTubeSearchProvider.parseDuration(""));
    }

    @Test
    void leVisualizacoesEmPortuguesEEmIngles() {
        assertEquals(9_716_848L, InnerTubeSearchProvider.parseViews("9.716.848 visualizações"));
        assertEquals(83_900L, InnerTubeSearchProvider.parseViews("83,9 mil visualizações"));
        assertEquals(1_200_000L, InnerTubeSearchProvider.parseViews("1,2 mi de visualizações"));
        assertEquals(1_800_000_000L, InnerTubeSearchProvider.parseViews("1.8B views"));
        assertEquals(42_000L, InnerTubeSearchProvider.parseViews("42K views"));
        assertEquals(1234L, InnerTubeSearchProvider.parseViews("1.234 visualizações"));
        assertNull(InnerTubeSearchProvider.parseViews(""));
        assertNull(InnerTubeSearchProvider.parseViews("Sem visualizações"));
    }
}
