package br.com.palco.media.resilience;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

/**
 * Disjuntores por servidor de vídeo (Fase D): um servidor que falha não derruba
 * os outros, e o texto do log diz o host, o estado e quanto falta.
 */
class HostCircuitTest {

    private final AtomicLong clock = new AtomicLong(5_000_000);

    @Test
    void hostDeUmEndereco() {
        assertEquals("rr3---sn-abc.googlevideo.com",
                HostCircuit.hostOf("https://RR3---sn-ABC.googlevideo.com/videoplayback?id=1"));
        assertEquals("127.0.0.1", HostCircuit.hostOf("http://127.0.0.1:8790/video.mp4"));
        assertEquals("?", HostCircuit.hostOf(null));
        assertEquals("?", HostCircuit.hostOf("   "));
        assertEquals("?", HostCircuit.hostOf("não é um endereço"));
    }

    @Test
    void falhasDeUmServidorNaoAfetamOutro() {
        HostCircuit c = new HostCircuit(2, 30_000, clock::get);
        String a = "https://a.example/video";
        String b = "https://b.example/video";
        c.recordFailure(a);
        c.recordFailure(a);
        assertFalse(c.allows(a));
        assertTrue(c.allows(b), "o outro servidor segue livre");
        assertEquals(0, c.failures(b));
        assertEquals(CircuitBreaker.State.CLOSED, c.state(b));
    }

    @Test
    void padraoEhTresFalhasE30SegundosDeDescanso() {
        assertEquals(3, HostCircuit.DEFAULT_FAILURES);
        assertEquals(30_000, HostCircuit.DEFAULT_OPEN_MS);
        HostCircuit c = new HostCircuit();
        String url = "https://c.example/video";
        c.recordFailure(url);
        c.recordFailure(url);
        assertTrue(c.allows(url));
        c.recordFailure(url);
        assertFalse(c.allows(url));
        assertEquals(CircuitBreaker.State.OPEN, c.state(url));
        assertTrue(c.retryAfterMs(url) > 29_000 && c.retryAfterMs(url) <= 30_000, "descanso de 30 s");
    }

    @Test
    void sucessoFechaEZeraFalhasDoServidor() {
        HostCircuit c = new HostCircuit(2, 30_000, clock::get);
        String url = "https://d.example/video";
        c.recordFailure(url);
        c.recordSuccess(url);
        assertEquals(0, c.failures(url));
        assertEquals(CircuitBreaker.State.CLOSED, c.state(url));
        assertTrue(c.allows(url));
    }

    @Test
    void descansoVencidoDeixaPassarUmTesteEOutroPedidoEspera() {
        HostCircuit c = new HostCircuit(1, 30_000, clock::get);
        String url = "https://e.example/video";
        c.recordFailure(url);
        assertFalse(c.allows(url));
        clock.addAndGet(30_000);
        assertEquals(CircuitBreaker.State.HALF_OPEN, c.state(url));
        assertTrue(c.allows(url));
        assertFalse(c.allows(url), "teste em andamento");
        c.abandon(url);
        assertTrue(c.allows(url), "sessão de teste fechada sem resposta libera outro teste");
    }

    @Test
    void textoDoLogDizOHostOEstadoEODescanso() {
        HostCircuit c = new HostCircuit(3, 30_000, clock::get);
        String url = "https://f.example/video";
        assertEquals("f.example: fechado", c.describe(url));
        c.recordFailure(url);
        assertEquals("f.example: fechado (1 falha(s))", c.describe(url));
        c.recordFailure(url);
        c.recordFailure(url);
        clock.addAndGet(12_000);
        assertEquals("f.example: aberto (3 falha(s); nova tentativa em 18 s)", c.describe(url));
        clock.addAndGet(18_000);
        assertTrue(c.describe(url).startsWith("f.example: meio aberto (3 falha(s)"));
    }

    @Test
    void retratoDeTodosOsServidoresEmOrdemDeNome() {
        HostCircuit c = new HostCircuit(1, 30_000, clock::get);
        c.recordFailure("https://zeta.example/v");
        c.recordFailure("https://alfa.example/v");
        c.recordSuccess("https://meio.example/v");
        var snap = c.snapshot();
        assertEquals(java.util.List.of("alfa.example", "meio.example", "zeta.example"), java.util.List.copyOf(snap.keySet()));
        assertEquals("OPEN (1 falha(s))", snap.get("alfa.example"));
        assertEquals("CLOSED (0 falha(s))", snap.get("meio.example"));
    }

    @Test
    void enderecoInvalidoViraUmUnicoServidorDesconhecido() {
        HostCircuit c = new HostCircuit(1, 30_000, clock::get);
        c.recordFailure("???");
        assertEquals(1, c.failures(""));
        assertFalse(c.allows("http://[inválido"));
    }
}
