package br.com.palco.media;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Janela de partida: o mesmo tamanho em bytes (~2 MB) para qualquer altura. */
class StartWindowTest {

    @Test
    void janelaSegueOConsumoDeCadaAltura() {
        // ~2 MB divididos pelo que a altura consome por segundo (needBpsFor).
        assertEquals(4, PlaybackService.startWindowSeconds(1080, 10));
        assertEquals(7, PlaybackService.startWindowSeconds(720, 10));
        assertEquals(10, PlaybackService.startWindowSeconds(480, 10));
        assertEquals(10, PlaybackService.startWindowSeconds(360, 10));
    }

    @Test
    void respeitaOTetoDePreCargaConfigurado() {
        assertEquals(4, PlaybackService.startWindowSeconds(1080, 5));
        assertEquals(2, PlaybackService.startWindowSeconds(1080, 1)); // nunca menos de 2 s
    }

    @Test
    void alturasAltasFicamNoMinimoDeDoisSegundos() {
        assertEquals(2, PlaybackService.startWindowSeconds(1440, 10));
        assertEquals(2, PlaybackService.startWindowSeconds(2160, 10));
        // Altura desconhecida conta como 360p (o mais leve): a janela longa cabe no teto.
        assertEquals(10, PlaybackService.startWindowSeconds(0, 10));
    }

    @Test
    void quantoMaiorAAlturaMenorAJanelaEmSegundos() {
        int anterior = Integer.MAX_VALUE;
        for (int h : new int[]{360, 480, 720, 1080, 1440, 2160}) {
            int seconds = PlaybackService.startWindowSeconds(h, 10);
            assertTrue(seconds <= anterior, "altura " + h + " pediu " + seconds + " s (antes " + anterior + ")");
            anterior = seconds;
        }
        // Em 1080p a janela é de ~2,2 MB: o mesmo tamanho das outras alturas.
        double bytes1080 = PlaybackService.startWindowSeconds(1080, 10) * PlaybackService.needBpsFor(1080);
        assertTrue(bytes1080 >= 1_800_000 && bytes1080 <= 2_500_000, "1080p: " + bytes1080);
    }
}
