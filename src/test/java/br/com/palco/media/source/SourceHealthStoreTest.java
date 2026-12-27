package br.com.palco.media.source;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Saúde por plano de acesso e plano grudado, com persistência tolerante a arquivo ruim. */
class SourceHealthStoreTest {

    @TempDir
    Path dir;

    private Path file() {
        return dir.resolve("source-health.json");
    }

    @Test
    void comecaVazioQuandoNaoHaArquivo() {
        SourceHealthStore s = new SourceHealthStore(file());
        assertEquals("", s.sticky());
        assertTrue(s.snapshot().isEmpty());
        assertFalse(s.blocked("cookies"));
        assertFalse(s.blocked(SourceHealthStore.STANDARD));
        assertFalse(Files.exists(file()), "só grava quando algo muda");
    }

    @Test
    void sucessoZeraAsFalhasSeguidasEConta() {
        SourceHealthStore s = new SourceHealthStore(file());
        s.recordFailure("cookies", false);
        assertEquals(1, s.snapshot().get("cookies").consecutiveFailures());
        assertFalse(s.blocked("cookies"), "uma falha comum ainda não é castigo");

        s.recordSuccess("cookies");
        SourceHealthStore.Entry e = s.snapshot().get("cookies");
        assertEquals(1, e.successes());
        assertEquals(0, e.consecutiveFailures());
        assertTrue(e.lastSuccessAt() > 0);
        assertFalse(s.blocked("cookies"));
    }

    @Test
    void recusaDoServidorDeVideoMandaParaOCastigoNaHora() {
        SourceHealthStore s = new SourceHealthStore(file());
        s.recordFailure("cookies", true);
        assertTrue(s.blocked("cookies"));
        assertTrue(s.snapshot().get("cookies").blockedUntil() > System.currentTimeMillis());
    }

    @Test
    void duasFalhasSeguidasColocamDeCastigo() {
        SourceHealthStore s = new SourceHealthStore(file());
        s.recordFailure("standard", false);
        assertFalse(s.blocked(SourceHealthStore.STANDARD));
        s.recordFailure(SourceHealthStore.STANDARD, false);
        assertTrue(s.blocked(SourceHealthStore.STANDARD), "duas seguidas já bastam");
    }

    @Test
    void sucessoDepoisDaRecusaLimpaOCastigo() {
        SourceHealthStore s = new SourceHealthStore(file());
        s.recordFailure("cookies", true);
        assertTrue(s.blocked("cookies"));
        s.recordSuccess("cookies");
        assertFalse(s.blocked("cookies"));
        assertEquals(0, s.snapshot().get("cookies").blockedUntil());
    }

    @Test
    void castigoVenceComOTempo() {
        AtomicLong now = new AtomicLong(1_000_000L);
        SourceHealthStore s = new SourceHealthStore(file(), now::get);
        s.recordFailure("cookies", true);
        assertTrue(s.blocked("cookies"));
        now.addAndGet(SourceHealthStore.BLOCK_MS - 1);
        assertTrue(s.blocked("cookies"), "ainda dentro do prazo");
        now.addAndGet(2);
        assertFalse(s.blocked("cookies"), "prazo vencido");
    }

    @Test
    void planoGrudadoPersisteEntreInstancias() {
        SourceHealthStore a = new SourceHealthStore(file());
        a.recordSuccess("cookies");
        a.stick("cookies");
        assertEquals("cookies", a.sticky());

        SourceHealthStore b = new SourceHealthStore(file());
        assertEquals("cookies", b.sticky(), "o plano grudado sobrevive a fechar e abrir o app");
        assertEquals(1, b.snapshot().get("cookies").successes());
    }

    @Test
    void planoGrudadoRecusadoDeixaDeSerOPreferido() {
        SourceHealthStore s = new SourceHealthStore(file());
        s.stick("cookies");
        s.recordFailure("cookies", true);
        assertEquals("", s.sticky());
        assertTrue(s.blocked("cookies"));
        // outra instância vê o mesmo estado (o arquivo foi regravado)
        assertEquals("", new SourceHealthStore(file()).sticky());
    }

    @Test
    void falhaComumDoPlanoGrudadoNaoDesfazOGrudo() {
        SourceHealthStore s = new SourceHealthStore(file());
        s.stick("cookies");
        s.recordFailure("cookies", false);
        assertEquals("cookies", s.sticky(), "uma falha isolada não tira o plano grudado");
    }

    @Test
    void stickAceitaVazioENuloParaLimpar() {
        SourceHealthStore s = new SourceHealthStore(file());
        s.stick("cookies");
        s.stick(null);
        assertEquals("", s.sticky());
        s.stick("cookies");
        s.stick("");
        assertEquals("", s.sticky());
    }

    @Test
    void clearEsqueceTudo() {
        SourceHealthStore s = new SourceHealthStore(file());
        s.recordSuccess("cookies");
        s.stick("cookies");
        s.clear();
        assertEquals("", s.sticky());
        assertTrue(s.snapshot().isEmpty());
        assertTrue(new SourceHealthStore(file()).snapshot().isEmpty());
    }

    @Test
    void arquivoCorrompidoRecomecaSemDerrubar() throws Exception {
        Files.writeString(file(), "{ isto não é json");
        SourceHealthStore s = new SourceHealthStore(file());
        assertEquals("", s.sticky());
        assertTrue(s.snapshot().isEmpty());
        s.recordSuccess("cookies");
        assertEquals(1, new SourceHealthStore(file()).snapshot().get("cookies").successes(),
                "o arquivo ruim é substituído no próximo salvamento");
    }

    @Test
    void leituraIgnoraCastigoVencidoEValoresNegativos() throws Exception {
        long now = System.currentTimeMillis();
        Files.writeString(file(), """
                {
                  "version": 1,
                  "sticky": "cookies",
                  "entries": {
                    "standard": { "successes": 3, "consecutiveFailures": -4, "lastSuccessAt": -9,
                                  "lastFailureAt": 0, "blockedUntil": %d },
                    "cookies": { "successes": -1, "consecutiveFailures": 2, "lastSuccessAt": 0,
                                 "lastFailureAt": %d, "blockedUntil": %d }
                  },
                  "campoDesconhecido": true
                }
                """.formatted(now - 60_000, now - 5_000, now + 60_000));
        SourceHealthStore s = new SourceHealthStore(file());
        assertEquals("cookies", s.sticky());
        assertFalse(s.blocked(SourceHealthStore.STANDARD), "castigo vencido não conta mais");
        assertEquals(0, s.snapshot().get("standard").consecutiveFailures());
        assertTrue(s.blocked("cookies"));
        assertEquals(0, s.snapshot().get("cookies").successes());
    }

    @Test
    void naoDeixaArquivoTemporarioParaTras() {
        SourceHealthStore s = new SourceHealthStore(file());
        s.recordSuccess("cookies");
        s.stick("cookies");
        assertTrue(Files.isRegularFile(file()));
        assertFalse(Files.exists(file().resolveSibling("source-health.json.tmp")));
    }

    @Test
    void apelidoDoPlanoPadraoEhStandard() {
        assertEquals(SourceHealthStore.STANDARD, SourceHealthStore.slugOf(null));
        assertEquals(SourceHealthStore.STANDARD, SourceHealthStore.slugOf("  "));
        assertEquals(SourceHealthStore.STANDARD, SourceHealthStore.slugOf(""));
        assertEquals("cookies", SourceHealthStore.slugOf("cookies"));
        Map<String, SourceHealthStore.Entry> snap = new SourceHealthStore(file()).snapshot();
        assertNotNull(snap);
        assertTrue(snap.isEmpty());
    }
}
