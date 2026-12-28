package br.com.palco.media.resilience;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

/**
 * Disjuntor de um servidor (Fase D): fecha com falhas seguidas, abre no limite,
 * descansa, deixa passar um único pedido de teste no meio aberto e decide pelo
 * resultado do teste se fecha ou volta a abrir.
 */
class CircuitBreakerTest {

    private final AtomicLong clock = new AtomicLong(1_000_000);

    private CircuitBreaker breaker(int threshold, long openMs) {
        return new CircuitBreaker(threshold, openMs, clock::get);
    }

    @Test
    void comecaFechadoEDeixaPassar() {
        CircuitBreaker b = breaker(3, 30_000);
        assertEquals(CircuitBreaker.State.CLOSED, b.state());
        assertTrue(b.allow());
        assertEquals(0, b.failures());
        assertEquals(0, b.retryAfterMs());
        assertEquals(3, b.failureThreshold());
        assertEquals(30_000, b.openMs());
    }

    @Test
    void falhasAbaixoDoLimiteMantemFechadoEAbreNoLimite() {
        CircuitBreaker b = breaker(3, 30_000);
        b.recordFailure();
        assertEquals(CircuitBreaker.State.CLOSED, b.state());
        assertEquals(1, b.failures());
        assertTrue(b.allow());
        b.recordFailure();
        assertEquals(CircuitBreaker.State.CLOSED, b.state());
        assertEquals(2, b.failures());
        b.recordFailure();
        assertEquals(CircuitBreaker.State.OPEN, b.state());
        assertEquals(3, b.failures());
        assertFalse(b.allow(), "aberto: recusa na hora");
        assertEquals(30_000, b.retryAfterMs());
    }

    @Test
    void abertoRecusaAteOFimDoDescansoEDepoisDeixaPassarUmTeste() {
        CircuitBreaker b = breaker(1, 30_000);
        b.recordFailure();
        clock.addAndGet(29_999);
        assertFalse(b.allow());
        assertEquals(1, b.retryAfterMs());
        clock.addAndGet(1);
        assertEquals(CircuitBreaker.State.HALF_OPEN, b.state(), "vencido o descanso, aparece meio aberto");
        assertTrue(b.allow(), "primeiro pedido depois do descanso é o teste");
        assertFalse(b.allow(), "enquanto o teste está em andamento, outro pedido não passa");
    }

    @Test
    void testeBemSucedidoFechaEZeraAsFalhas() {
        CircuitBreaker b = breaker(2, 30_000);
        b.recordFailure();
        b.recordFailure();
        clock.addAndGet(30_000);
        assertTrue(b.allow());
        b.recordSuccess();
        assertEquals(CircuitBreaker.State.CLOSED, b.state());
        assertEquals(0, b.failures());
        assertTrue(b.allow());
        assertEquals(0, b.retryAfterMs());
    }

    @Test
    void testeQueFalhaVoltaAAbrirComDescansoNovo() {
        CircuitBreaker b = breaker(3, 30_000);
        b.recordFailure();
        b.recordFailure();
        b.recordFailure();
        clock.addAndGet(30_000);
        assertTrue(b.allow());
        clock.addAndGet(500);
        b.recordFailure();
        assertEquals(CircuitBreaker.State.OPEN, b.state());
        assertEquals(4, b.failures());
        assertFalse(b.allow());
        assertEquals(30_000, b.retryAfterMs(), "o descanso recomeça do zero");
        clock.addAndGet(29_999);
        assertFalse(b.allow());
    }

    @Test
    void testeAbandonadoLiberaOutroTeste() {
        CircuitBreaker b = breaker(1, 30_000);
        b.recordFailure();
        clock.addAndGet(30_000);
        assertTrue(b.allow());
        assertFalse(b.allow());
        b.abandon();
        assertEquals(CircuitBreaker.State.HALF_OPEN, b.state());
        assertTrue(b.allow(), "sessão fechada sem resposta: outro teste pode sair");
    }

    @Test
    void consultarOEstadoNaoConsomeOTeste() {
        CircuitBreaker b = breaker(1, 30_000);
        b.recordFailure();
        clock.addAndGet(30_000);
        assertEquals(CircuitBreaker.State.HALF_OPEN, b.state());
        assertEquals(CircuitBreaker.State.HALF_OPEN, b.state());
        assertTrue(b.allow());
    }

    @Test
    void sucessoComDisjuntorFechadoZeraFalhasAcumuladas() {
        CircuitBreaker b = breaker(3, 30_000);
        b.recordFailure();
        b.recordFailure();
        b.recordSuccess();
        assertEquals(0, b.failures());
        assertEquals(CircuitBreaker.State.CLOSED, b.state());
        b.recordFailure();
        b.recordFailure();
        assertEquals(CircuitBreaker.State.CLOSED, b.state(), "duas falhas depois do sucesso não abrem");
    }

    @Test
    void parametrosInvalidosSaoCorrigidosParaOMinimo() {
        // Relógio injetado: com o relógio real, 1 ms de descanso às vezes já tinha
        // vencido entre as duas chamadas e o teste falhava conforme a carga da máquina.
        long[] now = {1_000L};
        CircuitBreaker b = new CircuitBreaker(0, 0, () -> now[0]);
        assertEquals(1, b.failureThreshold());
        assertEquals(1, b.openMs());
        b.recordFailure();
        assertEquals(CircuitBreaker.State.OPEN, b.state());
        assertFalse(b.allow(), "com descanso de 1 ms, ainda recusa no mesmo instante");
        now[0] += 2;
        assertTrue(b.allow(), "vencido o descanso, passa um pedido de teste");
        assertEquals(CircuitBreaker.State.HALF_OPEN, b.state());
        assertFalse(b.allow(), "meio aberto com o teste em andamento recusa outro pedido");
    }
}
