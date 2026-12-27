package br.com.palco.ui;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Leitura dos itens do seletor de qualidade da tela do operador ("Automática" = 0). */
class PlayerViewQualityTest {

    @Test
    void automaticaValeZero() {
        assertEquals(0, PlayerView.qualityHeightOf("Automática"));
        assertEquals(0, PlayerView.qualityHeightOf(null));
        assertEquals(0, PlayerView.qualityHeightOf(""));
    }

    @Test
    void alturaVemDoInicioDoRotulo() {
        assertEquals(360, PlayerView.qualityHeightOf("360p"));
        assertEquals(480, PlayerView.qualityHeightOf("480p"));
        assertEquals(720, PlayerView.qualityHeightOf("720p"));
        assertEquals(1080, PlayerView.qualityHeightOf("1080p"));
        assertEquals(1440, PlayerView.qualityHeightOf("1440p"));
        assertEquals(2160, PlayerView.qualityHeightOf("2160p"));
    }
}
