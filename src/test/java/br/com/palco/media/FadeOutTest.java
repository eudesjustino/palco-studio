package br.com.palco.media;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Fade-out do fim do vídeo: volume e escurecimento da imagem. */
class FadeOutTest {

    private static final long FADE = 1500;

    @Test
    void antesDoTrechoFinalFicaCheio() {
        assertEquals(1.0, FadeOut.factor(0, 60_000, FADE), 1e-9);
        assertEquals(1.0, FadeOut.factor(58_500, 60_000, FADE), 1e-9);
        assertEquals(0.0, FadeOut.dim(58_500, 60_000, FADE), 1e-9);
    }

    @Test
    void noMeioDoFadeCaiPelaMetade() {
        // Últimos 1500 ms de um vídeo de 60 s: o meio do fade é 59 250 ms.
        assertEquals(0.5, FadeOut.factor(59_250, 60_000, FADE), 1e-9);
        assertEquals(0.5, FadeOut.dim(59_250, 60_000, FADE), 1e-9);
    }

    @Test
    void noFimZeraImagemEVolume() {
        assertEquals(0.0, FadeOut.factor(60_000, 60_000, FADE), 1e-9);
        assertEquals(1.0, FadeOut.dim(60_000, 60_000, FADE), 1e-9);
        assertEquals(0, FadeOut.volume(80, FadeOut.factor(60_000, 60_000, FADE)));
    }

    @Test
    void semDuracaoOuSemFadeNaoEscurece() {
        assertEquals(1.0, FadeOut.factor(5_000, 0, FADE), 1e-9);
        assertEquals(1.0, FadeOut.factor(5_000, 60_000, 0), 1e-9);
        assertEquals(0.0, FadeOut.dim(5_000, 0, FADE), 1e-9);
    }

    @Test
    void clipeCurtoNuncaUsaMaisQueMetade() {
        // Mídia de 2 s com fade de 1,5 s: o fade vale no máximo 1 s (metade).
        assertEquals(1_000, FadeOut.span(2_000, FADE));
        assertEquals(1.0, FadeOut.factor(1_000, 2_000, FADE), 1e-9);
        assertEquals(0.5, FadeOut.factor(1_500, 2_000, FADE), 1e-9);
        assertEquals(0.0, FadeOut.factor(2_000, 2_000, FADE), 1e-9);
    }

    @Test
    void volumeAcompanhaOFade() {
        assertEquals(80, FadeOut.volume(80, 1.0));
        assertEquals(40, FadeOut.volume(80, 0.5));
        assertEquals(0, FadeOut.volume(80, 0.0));
        assertEquals(100, FadeOut.volume(150, 1.0));
        assertEquals(0, FadeOut.volume(-10, 1.0));
    }

    @Test
    void factorNuncaSaiDeZeroAUm() {
        for (long t = -500; t <= 61_000; t += 250) {
            double f = FadeOut.factor(t, 60_000, FADE);
            assertTrue(f >= 0.0 && f <= 1.0, "factor fora de 0..1 em t=" + t + ": " + f);
            double d = FadeOut.dim(t, 60_000, FADE);
            assertTrue(d >= 0.0 && d <= 1.0, "dim fora de 0..1 em t=" + t + ": " + d);
        }
    }
}
