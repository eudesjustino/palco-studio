package br.com.palco.playlist;

import br.com.palco.domain.Video;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PlaylistServiceTest {

    private PlaylistService playlist;

    private static Video video(String id) {
        return new Video(id, "Vídeo " + id, "Canal", 60, 10L, "", "https://youtu.be/" + id, false);
    }

    @BeforeEach
    void setUp() {
        playlist = new PlaylistService();
    }

    @Test
    void adicionaSemDuplicatas() {
        assertTrue(playlist.add(video("a")));
        assertFalse(playlist.add(video("a")));
        assertFalse(playlist.add(null));
        assertEquals(1, playlist.items().size());
        assertTrue(playlist.contains("a"));
    }

    @Test
    void playNowSelecionaExistenteOuInsereDepoisDoAtual() {
        playlist.add(video("a"));
        playlist.add(video("b"));
        playlist.add(video("c"));
        assertEquals(0, playlist.playNow(video("a")), "existente apenas seleciona");
        assertEquals(3, playlist.items().size());
        assertEquals(1, playlist.playNow(video("x")), "novo entra depois do atual");
        assertEquals("x", playlist.current().id);
        assertEquals(4, playlist.items().size());
    }

    @Test
    void playNowEmFilaVaziaInsereNoInicio() {
        assertEquals(0, playlist.playNow(video("a")));
        assertEquals("a", playlist.current().id);
    }

    @Test
    void removeAjustaIndiceAtual() {
        playlist.add(video("a"));
        playlist.add(video("b"));
        playlist.add(video("c"));
        playlist.setCurrentIndex(2);
        assertTrue(playlist.remove(0));
        assertEquals("c", playlist.current().id);
        assertFalse(playlist.remove(99));
    }

    @Test
    void moverReordenaEMantemAtual() {
        playlist.add(video("a"));
        playlist.add(video("b"));
        playlist.add(video("c"));
        playlist.setCurrentIndex(1);
        assertTrue(playlist.move(0, 2));
        assertEquals("b", playlist.items().get(0).id);
        assertEquals("a", playlist.items().get(2).id);
        assertEquals("b", playlist.current().id);
        assertFalse(playlist.move(0, 0));
    }

    @Test
    void limparRemoveTudoEInvalidaIndice() {
        playlist.add(video("a"));
        playlist.setCurrentIndex(0);
        playlist.clear();
        assertEquals(0, playlist.items().size());
        assertEquals(-1, playlist.currentIndex());
        assertNull(playlist.current());
    }

    @Test
    void tituloPersonalizadoSubstituiApenasNaExibicao() {
        playlist.add(video("a"));
        assertTrue(playlist.setLabel(0, "  Louvor especial: Adriana, Provia e Verde  "));
        Video stored = playlist.items().get(0);
        assertTrue(stored.hasCustomLabel());
        assertEquals("Louvor especial: Adriana, Provia e Verde", stored.displayTitle());
        assertEquals("Vídeo a", stored.title, "o nome original do vídeo é preservado");

        assertTrue(playlist.setLabel(0, "   "));
        assertFalse(playlist.items().get(0).hasCustomLabel());
        assertEquals("Vídeo a", playlist.items().get(0).displayTitle());
        assertFalse(playlist.setLabel(9, "x"));
    }

    @Test
    void indiceForaDaFaixaNaoSeleciona() {
        playlist.add(video("a"));
        playlist.setCurrentIndex(5);
        assertEquals(-1, playlist.currentIndex());
        playlist.setCurrentIndex(-3);
        assertEquals(-1, playlist.currentIndex());
    }
}
