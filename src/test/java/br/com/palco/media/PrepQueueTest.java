package br.com.palco.media;

import br.com.palco.domain.Video;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Fila de preparo preditiva: prioridade, origem, deduplicação e interrupção. */
class PrepQueueTest {

    private static Video video(String id) {
        Video v = new Video();
        v.id = id;
        v.title = "Vídeo " + id;
        return v;
    }

    private static PrepQueue.Demand demand(String origin, String id, int priority) {
        return new PrepQueue.Demand(origin, video(id), priority);
    }

    @Test
    void preparaNaOrdemDaPrioridade() {
        PrepQueue q = new PrepQueue();
        q.replace("busca", List.of(
                demand("busca", "ahead1", PrepQueue.PRIORITY_AHEAD),
                demand("busca", "visivel1", PrepQueue.PRIORITY_VISIBLE),
                demand("busca", "visivel2", PrepQueue.PRIORITY_VISIBLE)));
        q.replace("mouse", List.of(demand("mouse", "mouse1", PrepQueue.PRIORITY_MOUSE)));
        q.replace("fila", List.of(demand("fila", "proximo", PrepQueue.PRIORITY_NEXT)));

        assertEquals("mouse1", q.peek().videoId());
        q.done(q.peek());
        assertEquals("proximo", q.peek().videoId());
        q.done(q.peek());
        assertEquals("visivel1", q.peek().videoId());
        q.done(q.peek());
        assertEquals("visivel2", q.peek().videoId());
        q.done(q.peek());
        assertEquals("ahead1", q.peek().videoId());
        q.done(q.peek());
        assertNull(q.peek());
    }

    @Test
    void empateValeOPedidoMaisAntigo() {
        PrepQueue q = new PrepQueue();
        q.replace("busca", List.of(
                demand("busca", "primeiro", PrepQueue.PRIORITY_VISIBLE),
                demand("busca", "segundo", PrepQueue.PRIORITY_VISIBLE)));
        assertEquals("primeiro", q.peek().videoId());
        q.done(q.peek());
        assertEquals("segundo", q.peek().videoId());
    }

    @Test
    void mesmoVideoEmDuasOrigensValeAMaisUrgente() {
        PrepQueue q = new PrepQueue();
        q.replace("busca", List.of(demand("busca", "x", PrepQueue.PRIORITY_AHEAD)));
        q.replace("mouse", List.of(demand("mouse", "x", PrepQueue.PRIORITY_MOUSE)));
        q.replace("fila", List.of(demand("fila", "outro", PrepQueue.PRIORITY_VISIBLE)));
        assertEquals(2, q.size());
        assertEquals("x", q.peek().videoId());
        assertEquals(PrepQueue.PRIORITY_MOUSE, q.peek().priority());
    }

    @Test
    void substituirUmaOrigemNaoApagaOPedidoDaOutra() {
        PrepQueue q = new PrepQueue();
        q.replace("busca", List.of(demand("busca", "x", PrepQueue.PRIORITY_VISIBLE)));
        q.replace("fila", List.of(demand("fila", "x", PrepQueue.PRIORITY_BACKGROUND)));
        // A busca rolou: "x" saiu da tela, mas continua na Fila.
        q.replace("busca", List.of(demand("busca", "outro", PrepQueue.PRIORITY_VISIBLE)));
        assertTrue(q.contains("x"));
        assertEquals(PrepQueue.PRIORITY_BACKGROUND, q.priorityOf("x"));
        assertTrue(q.contains("outro"));
    }

    @Test
    void sairDaTelaTiraDaFila() {
        PrepQueue q = new PrepQueue();
        q.replace("busca", List.of(
                demand("busca", "visivel", PrepQueue.PRIORITY_VISIBLE),
                demand("busca", "abaixo", PrepQueue.PRIORITY_AHEAD)));
        // Rolou: só "abaixo" ficou visível.
        q.replace("busca", List.of(demand("busca", "abaixo", PrepQueue.PRIORITY_VISIBLE)));
        assertFalse(q.contains("visivel"));
        assertEquals(PrepQueue.PRIORITY_VISIBLE, q.priorityOf("abaixo"));
        assertEquals(1, q.size());
    }

    @Test
    void itemQueSaiuDaFilaInterrompeOPreparo() {
        PrepQueue q = new PrepQueue();
        q.replace("busca", List.of(demand("busca", "x", PrepQueue.PRIORITY_VISIBLE)));
        PrepQueue.Item item = q.peek();
        assertNotNull(item);
        assertFalse(q.preempted(item));
        q.replace("busca", List.of());
        assertTrue(q.preempted(item));
    }

    @Test
    void itemMaisUrgenteInterrompeOCorrente() {
        PrepQueue q = new PrepQueue();
        q.replace("busca", List.of(
                demand("busca", "visivel", PrepQueue.PRIORITY_VISIBLE),
                demand("busca", "outro", PrepQueue.PRIORITY_VISIBLE)));
        PrepQueue.Item item = q.peek();
        assertEquals("visivel", item.videoId());
        assertFalse(q.preempted(item));
        // O mouse pousou em outro cartão.
        q.replace("mouse", List.of(demand("mouse", "mouse1", PrepQueue.PRIORITY_MOUSE)));
        assertTrue(q.preempted(item));
        // O próprio item ficar mais urgente não interrompe: o trabalho é o mesmo.
        q.replace("mouse", List.of(demand("mouse", "visivel", PrepQueue.PRIORITY_MOUSE)));
        assertFalse(q.preempted(item));
    }

    @Test
    void filaDoMesmoItemMaisUrgenteNaoInterrompe() {
        PrepQueue q = new PrepQueue();
        q.replace("fila", List.of(demand("fila", "x", PrepQueue.PRIORITY_VISIBLE)));
        PrepQueue.Item item = q.peek();
        q.replace("mouse", List.of(demand("mouse", "x", PrepQueue.PRIORITY_MOUSE)));
        assertFalse(q.preempted(item));
        assertEquals(PrepQueue.PRIORITY_MOUSE, q.priorityOf("x"));
    }

    @Test
    void ordemPorPrioridadeParaLog() {
        PrepQueue q = new PrepQueue();
        q.replace("fila", List.of(
                demand("fila", "fundo", PrepQueue.PRIORITY_BACKGROUND),
                demand("fila", "proximo", PrepQueue.PRIORITY_NEXT)));
        q.replace("busca", List.of(demand("busca", "visivel", PrepQueue.PRIORITY_VISIBLE)));
        assertEquals(List.of("proximo", "visivel", "fundo"), q.idsByPriority());
    }

    @Test
    void removeEEsvazia() {
        PrepQueue q = new PrepQueue();
        q.replace("busca", List.of(demand("busca", "a", PrepQueue.PRIORITY_VISIBLE)));
        q.replace("fila", List.of(demand("fila", "b", PrepQueue.PRIORITY_VISIBLE)));
        q.remove("a");
        assertFalse(q.contains("a"));
        assertTrue(q.contains("b"));
        q.clear();
        assertTrue(q.isEmpty());
        assertNull(q.peek());
    }
}
