package br.com.palco.ui;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BootProgressBarTest {

    @Test
    void comecaVaziaEmZeroPorCento() {
        BootProgressBar bar = new BootProgressBar();
        assertEquals(0, bar.fraction());
        assertEquals(0, bar.fillWidth());
        assertEquals("0%", bar.percentText());
    }

    @Test
    void metadeDoProgressoPreencheMetadeDaBarra() {
        BootProgressBar bar = new BootProgressBar();
        bar.setFraction(0.5);
        assertEquals(150, bar.fillWidth());
        assertEquals("50%", bar.percentText());
        bar.setFraction(1.0);
        assertEquals(BootProgressBar.WIDTH, bar.fillWidth());
        assertEquals("100%", bar.percentText());
    }

    @Test
    void porcentagemArredondaParaInteiro() {
        BootProgressBar bar = new BootProgressBar();
        bar.setFraction(0.456);
        assertEquals(136.8, bar.fillWidth(), 1e-9);
        assertEquals("46%", bar.percentText());
        bar.setFraction(0.994);
        assertEquals("99%", bar.percentText());
        bar.setFraction(0.995);
        assertEquals("100%", bar.percentText());
        bar.setFraction(0.004);
        assertEquals("0%", bar.percentText());
    }

    @Test
    void fracaoForaDeZeroUmEFicaLimitada() {
        BootProgressBar bar = new BootProgressBar();
        bar.setFraction(-3);
        assertEquals(0, bar.fraction());
        assertEquals(0, bar.fillWidth());
        bar.setFraction(7);
        assertEquals(1, bar.fraction());
        assertEquals(BootProgressBar.WIDTH, bar.fillWidth());
        assertEquals("100%", bar.percentText());
        bar.setFraction(Double.NaN);
        assertEquals(0, bar.fraction());
        assertEquals("0%", bar.percentText());
        bar.setFraction(Double.POSITIVE_INFINITY);
        assertEquals(1, bar.fraction());
        bar.setFraction(Double.NEGATIVE_INFINITY);
        assertEquals(0, bar.fraction());
    }

    @Test
    void barraNuncaSaiDoTrilhoNemDoTextoDePorcentagem() {
        BootProgressBar bar = new BootProgressBar();
        for (int i = -10; i <= 150; i++) {
            bar.setFraction(i / 100.0);
            assertTrue(bar.fillWidth() >= 0 && bar.fillWidth() <= BootProgressBar.WIDTH,
                    "largura fora do trilho em " + i + "%: " + bar.fillWidth());
            String text = bar.percentText();
            assertTrue(text.matches("\\d{1,3}%"), "texto inesperado: " + text);
            int valor = Integer.parseInt(text.substring(0, text.length() - 1));
            assertTrue(valor >= 0 && valor <= 100, "porcentagem fora de 0..100: " + text);
            // o texto e a barra contam a mesma história (diferença de no máximo 1 ponto do arredondamento)
            assertTrue(Math.abs(valor - bar.fraction() * 100) <= 0.5001,
                    "texto " + text + " não bate com a fração " + bar.fraction());
        }
    }
}
