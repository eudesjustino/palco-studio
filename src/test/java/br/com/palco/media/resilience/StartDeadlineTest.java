package br.com.palco.media.resilience;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * Prazo total do início (clique → primeiro quadro, Fase D): um só prazo de
 * ponta a ponta, com o restante e o progresso calculados a partir do relógio
 * recebido.
 */
class StartDeadlineTest {

    @Test
    void prazoPadraoEhDe25Segundos() {
        assertEquals(25_000, StartDeadline.DEFAULT_TOTAL_MS);
    }

    @Test
    void restanteEVencimento() {
        StartDeadline d = StartDeadline.at(1_000, 25_000);
        assertEquals(1_000, d.startedAt());
        assertEquals(25_000, d.totalMs());
        assertEquals(26_000, d.deadlineAt());

        assertEquals(25_000, d.remaining(1_000));
        assertEquals(10_000, d.remaining(16_000));
        assertEquals(1, d.remaining(25_999));
        assertEquals(0, d.remaining(26_000));
        assertEquals(0, d.remaining(40_000), "depois de vencer continua 0, nunca negativo");

        assertFalse(d.expired(1_000));
        assertFalse(d.expired(25_999));
        assertTrue(d.expired(26_000));
        assertTrue(d.expired(30_000));
    }

    @Test
    void progressoDeZeroAUM() {
        StartDeadline d = StartDeadline.at(1_000, 25_000);
        assertEquals(0.0, d.progress(1_000));
        assertEquals(0.2, d.progress(6_000), 1e-9);
        assertEquals(0.5, d.progress(13_500), 1e-9);
        assertEquals(1.0, d.progress(26_000), 1e-9);
        assertEquals(1.0, d.progress(99_000), 1e-9);
        assertEquals(0.0, d.progress(0), 1e-9, "relógio antes do início não passa de zero");
    }

    @Test
    void relogioAntesDoInicio() {
        StartDeadline d = StartDeadline.at(10_000, 25_000);
        assertFalse(d.expired(5_000));
        assertEquals(30_000, d.remaining(5_000), "o restante conta a partir de agora");
        assertEquals(0.0, d.progress(5_000));
    }

    @Test
    void prazoZeroJaNasceVencido() {
        StartDeadline d = StartDeadline.at(1_000, 0);
        assertEquals(1_000, d.deadlineAt());
        assertTrue(d.expired(1_000));
        assertEquals(0, d.remaining(1_000));
        assertEquals(1.0, d.progress(1_000));
    }

    @Test
    void prazoNegativoViraZero() {
        StartDeadline d = new StartDeadline(1_000, -500);
        assertEquals(0, d.totalMs());
        assertEquals(1_000, d.deadlineAt());
        assertTrue(d.expired(1_000));
    }

    @Test
    void textoDoPrazoEmSegundos() {
        assertEquals("25 s", StartDeadline.describe(25_000));
        assertEquals("30 s", StartDeadline.describe(30_000));
        assertEquals("1 s", StartDeadline.describe(0), "nunca diz 0 s");
        assertEquals("1 s", StartDeadline.describe(400));
        assertEquals("2 s", StartDeadline.describe(1_500));
        assertEquals("6 s", StartDeadline.describe(6_000));
    }
}
