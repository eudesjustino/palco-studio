package br.com.palco.media;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class BufferTrackerTest {

    @Test
    void cresceConformeOsBytesLidos() {
        BufferTracker t = new BufferTracker();
        t.start(1000);
        assertEquals(10_000, t.update(0, 100_000, 100));
        assertEquals(50_000, t.update(5_000, 100_000, 500));
        // Nunca recua, mesmo que o VLC releia um trecho.
        assertEquals(50_000, t.update(6_000, 100_000, 400));
    }

    @Test
    void depoisDeAvancarOBufferContinuaAFrenteDoPonteiro() {
        BufferTracker t = new BufferTracker();
        t.start(1000);
        t.update(10_000, 100_000, 200);
        // Avançou para 60 s: os bytes lidos até aqui (200) viram a base.
        t.onSeek(60_000, 200);
        assertEquals(60_000, t.update(60_000, 100_000, 200));
        // Mais 10% do arquivo lido a partir do novo ponto = +10 s.
        assertEquals(70_000, t.update(61_000, 100_000, 300));
    }

    @Test
    void voltarPreservaOTrechoJaCarregado() {
        BufferTracker t = new BufferTracker();
        t.start(1000);
        t.update(0, 100_000, 400);
        t.onSeek(0, 400);
        assertEquals(40_000, t.update(1_000, 100_000, 400));
    }

    @Test
    void tamanhoDesconhecidoLiberaABarraInteira() {
        BufferTracker t = new BufferTracker();
        t.start(0);
        assertEquals(100_000, t.update(1_000, 100_000, 123));
        t.reset();
        assertEquals(0, t.update(0, 0, 123));
    }
}
