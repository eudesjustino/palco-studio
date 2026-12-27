package br.com.palco.media.resilience;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import br.com.palco.media.resilience.ContentWatchdog.Action;
import br.com.palco.media.resilience.ContentWatchdog.Sample;
import br.com.palco.media.resilience.ContentWatchdog.Verdict;

/**
 * Vigia de conteúdo (Fase D), com relógio e amostras injetados: reprodução
 * normal nunca é interrompida; congelamento sobe os degraus empurrão → reabrir →
 * desistir; pausa, rede lenta e vídeo local não contam como travamento.
 */
class ContentWatchdogTest {

    private static Sample sample(long now, long pos, long frames, boolean buffering, long downloaded) {
        return new Sample(now, pos, frames, true, false, buffering, downloaded, pos * 2);
    }

    private static Sample playing(long now, long pos, long frames) {
        return sample(now, pos, frames, false, 10_000_000L + now);
    }

    private static Sample frozen(long now, long pos, long frames) {
        return sample(now, pos, frames, false, 10_000_000L);
    }

    @Test
    void reproducaoNormalNuncaAge() {
        ContentWatchdog w = new ContentWatchdog();
        for (long t = 0; t <= 20_000; t += 500) {
            Verdict v = w.sample(playing(t, t, t / 40));
            assertEquals(Action.NONE, v.action(), "t=" + t);
        }
        assertEquals(0, w.nudges());
        assertEquals(0, w.reopens());
        assertFalse(w.gaveUp());
        assertFalse(Verdict.NONE.acted());
        assertTrue(new Verdict(Action.NUDGE, "x").acted());
    }

    @Test
    void congelamentoSobeOsDegrausEmpurraoReabrirEDesistir() {
        ContentWatchdog w = new ContentWatchdog();
        assertEquals(Action.NONE, w.sample(frozen(0, 10_000, 100)).action(), "primeira amostra só fixa a base");
        assertEquals(Action.NONE, w.sample(frozen(500, 10_000, 100)).action());

        Verdict nudge = w.sample(frozen(3_500, 10_000, 100));
        assertEquals(Action.NUDGE, nudge.action());
        assertEquals("parado há 3 s", nudge.reason());
        assertEquals(1, w.nudges());

        w.onNudgeApplied();
        assertEquals(Action.NONE, w.sample(frozen(4_000, 10_000, 100)).action());
        assertEquals(Action.NONE, w.sample(frozen(9_000, 10_000, 100)).action());

        Verdict reopen = w.sample(frozen(9_500, 10_000, 100));
        assertEquals(Action.REOPEN, reopen.action());
        assertEquals("continua parado 9 s depois de reposicionar", reopen.reason());
        assertEquals(1, w.reopens());
        assertEquals(1, w.nudges(), "não pede um segundo empurrão");

        assertEquals(Action.NONE, w.sample(frozen(15_000, 10_000, 100)).action());
        Verdict giveUp = w.sample(frozen(15_500, 10_000, 100));
        assertEquals(Action.GIVE_UP, giveUp.action());
        assertEquals("continua parado 15 s depois de reabrir", giveUp.reason());
        assertTrue(w.gaveUp());
        assertEquals(Action.NONE, w.sample(frozen(20_000, 10_000, 100)).action(), "depois de desistir, silêncio");
    }

    @Test
    void oSaltoDoReposicionamentoNaoContaComoAvanco() {
        ContentWatchdog w = new ContentWatchdog();
        w.sample(frozen(0, 10_000, 100));
        w.sample(frozen(500, 10_000, 100));
        assertEquals(Action.NUDGE, w.sample(frozen(3_500, 10_000, 100)).action());

        w.onNudgeApplied();
        // O player salta 2 s para frente ao ser reposicionado: a amostra logo
        // depois do empurrão usa a posição nova como base, não é avanço.
        assertEquals(Action.NONE, w.sample(frozen(4_000, 12_000, 100)).action());
        assertEquals(Action.NONE, w.sample(frozen(4_500, 12_000, 100)).action());
        assertEquals(Action.REOPEN, w.sample(frozen(9_500, 12_000, 100)).action());
    }

    @Test
    void pausaDoOperadorNaoContaComoTravamento() {
        ContentWatchdog w = new ContentWatchdog();
        w.sample(frozen(0, 5_000, 50));
        for (long t = 500; t <= 20_000; t += 500) {
            Sample paused = new Sample(t, 5_000, 50, true, true, false, 10_000_000L, 10_000);
            assertEquals(Action.NONE, w.sample(paused).action());
        }
        assertEquals(0, w.nudges());
        // Voltou a tocar: a contagem recomeça do zero.
        assertEquals(Action.NONE, w.sample(frozen(20_500, 5_000, 50)).action(), "primeira amostra depois da pausa");
        assertEquals(Action.NONE, w.sample(frozen(21_000, 5_000, 50)).action());
        assertEquals(Action.NONE, w.sample(frozen(23_500, 5_000, 50)).action());
        assertEquals(Action.NUDGE, w.sample(frozen(24_000, 5_000, 50)).action());
    }

    @Test
    void playerForaDeReproducaoNaoConta() {
        ContentWatchdog w = new ContentWatchdog();
        w.sample(frozen(0, 5_000, 50));
        w.sample(frozen(500, 5_000, 50));
        for (long t = 1_000; t <= 10_000; t += 500) {
            Sample stopped = new Sample(t, 5_000, 50, false, false, false, 10_000_000L, 10_000);
            assertEquals(Action.NONE, w.sample(stopped).action());
        }
        assertEquals(0, w.nudges());
    }

    @Test
    void esperandoBufferComRedeEntregandoNaoConta() {
        ContentWatchdog w = new ContentWatchdog();
        assertEquals(Action.NONE, w.sample(sample(0, 1_000, 10, true, 1_000_000)).action());
        long downloaded = 1_000_000;
        for (long t = 500; t <= 12_000; t += 500) {
            downloaded += 200_000;
            assertEquals(Action.NONE, w.sample(sample(t, 1_000, 10, true, downloaded)).action(), "t=" + t);
        }
        assertEquals(0, w.nudges(), "rede lenta não é travamento");

        // A rede parou também: agora o congelamento conta.
        assertEquals(Action.NONE, w.sample(sample(12_500, 1_000, 10, true, downloaded)).action());
        assertEquals(Action.NONE, w.sample(sample(15_000, 1_000, 10, true, downloaded)).action());
        assertEquals(Action.NUDGE, w.sample(sample(15_500, 1_000, 10, true, downloaded)).action());
    }

    @Test
    void imagemCongeladaComOTempoAndandoPedeReabrir() {
        ContentWatchdog w = new ContentWatchdog();
        assertEquals(Action.NONE, w.sample(playing(0, 0, 0)).action());
        assertEquals(Action.NONE, w.sample(playing(500, 500, 0)).action());
        assertEquals(Action.NONE, w.sample(playing(1_000, 1_000, 0)).action());
        assertEquals(Action.NONE, w.sample(playing(1_500, 1_500, 0)).action());
        assertEquals(Action.NONE, w.sample(playing(2_000, 2_000, 0)).action());
        Verdict v = w.sample(playing(2_500, 2_500, 0));
        assertEquals(Action.REOPEN, v.action());
        assertEquals("o tempo anda mas nenhum quadro novo chegou em 3 s", v.reason());
        assertEquals(1, w.reopens());
        assertEquals(0, w.nudges(), "reposicionar não resolve decodificador parado");

        // Continua sem quadros novos: a segunda vez desiste.
        assertEquals(Action.NONE, w.sample(playing(3_000, 3_000, 0)).action());
        assertEquals(Action.GIVE_UP, w.sample(playing(5_000, 5_000, 0)).action());
        assertTrue(w.gaveUp());
    }

    @Test
    void quadrosVoltandoZeramAContagemDeImagemCongelada() {
        ContentWatchdog w = new ContentWatchdog();
        w.sample(playing(0, 0, 10));
        assertEquals(Action.NONE, w.sample(playing(500, 500, 10)).action());
        assertEquals(Action.NONE, w.sample(playing(1_000, 1_000, 10)).action());
        assertEquals(Action.NONE, w.sample(playing(1_500, 1_500, 11)).action(), "quadro novo");
        assertEquals(Action.NONE, w.sample(playing(2_000, 2_000, 12)).action());
        assertEquals(Action.NONE, w.sample(playing(3_500, 3_500, 13)).action());
        assertEquals(0, w.reopens());
        assertEquals(0, w.nudges());
    }

    @Test
    void semContagemDeQuadrosNaoHaAvisoDeImagemCongelada() {
        ContentWatchdog w = new ContentWatchdog();
        w.sample(frozen(0, 0, -1));
        for (long t = 500; t <= 2_500; t += 500) {
            assertEquals(Action.NONE, w.sample(frozen(t, t, -1)).action(), "t=" + t);
        }
        assertEquals(0, w.reopens());
        // Mas se o tempo também parar, o vigia age normalmente.
        w.sample(frozen(3_000, 2_500, -1));
        w.sample(frozen(3_500, 2_500, -1));
        assertEquals(Action.NUDGE, w.sample(frozen(6_500, 2_500, -1)).action());
    }

    @Test
    void seekParaTrasContaComoMovimento() {
        ContentWatchdog w = new ContentWatchdog();
        w.sample(playing(0, 60_000, 100));
        assertEquals(Action.NONE, w.sample(playing(500, 60_000, 100)).action());
        assertEquals(Action.NONE, w.sample(playing(1_000, 30_000, 100)).action(), "operador voltou o vídeo");
        assertEquals(Action.NONE, w.sample(playing(4_500, 30_000, 100)).action(), "congelou só desde 4,5 s");
        assertEquals(Action.NONE, w.sample(playing(6_000, 30_000, 100)).action());
        assertEquals(Action.NUDGE, w.sample(playing(7_500, 30_000, 100)).action());
    }

    @Test
    void semEmpurraoDisponivelPassaDiretoParaReabrir() {
        ContentWatchdog w = new ContentWatchdog(3_000, 2_000, 2_000, 2_500, 0, 1);
        w.sample(frozen(0, 1_000, 10));
        w.sample(frozen(500, 1_000, 10));
        assertEquals(Action.NONE, w.sample(frozen(3_500, 1_000, 10)).action(), "sem empurrão: só conta o tempo");
        assertEquals(Action.NONE, w.sample(frozen(5_000, 1_000, 10)).action());
        Verdict v = w.sample(frozen(5_500, 1_000, 10));
        assertEquals(Action.REOPEN, v.action());
        assertEquals(0, w.nudges());
        assertEquals(1, w.reopens());
    }

    @Test
    void semReaberturaDisponivelDesisteNoPrimeiroDegrau() {
        ContentWatchdog w = new ContentWatchdog(3_000, 2_000, 2_000, 2_500, 1, 0);
        w.sample(frozen(0, 1_000, 10));
        w.sample(frozen(500, 1_000, 10));
        assertEquals(Action.NUDGE, w.sample(frozen(3_500, 1_000, 10)).action());
        w.onNudgeApplied();
        assertEquals(Action.NONE, w.sample(frozen(4_000, 1_000, 10)).action());
        assertEquals(Action.NONE, w.sample(frozen(5_000, 1_000, 10)).action());
        assertEquals(Action.GIVE_UP, w.sample(frozen(5_500, 1_000, 10)).action());
        assertTrue(w.gaveUp());
        assertEquals(0, w.reopens());
    }

    @Test
    void resetEsqueceTudo() {
        ContentWatchdog w = new ContentWatchdog();
        w.sample(frozen(0, 10_000, 100));
        w.sample(frozen(500, 10_000, 100));
        w.sample(frozen(3_500, 10_000, 100));
        w.onNudgeApplied();
        w.sample(frozen(4_000, 10_000, 100));
        w.sample(frozen(9_500, 10_000, 100));
        assertEquals(1, w.reopens());
        w.reset();
        assertEquals(0, w.nudges());
        assertEquals(0, w.reopens());
        assertFalse(w.gaveUp());
        assertEquals(Action.NONE, w.sample(frozen(10_000, 10_000, 100)).action(), "precisa fixar a base de novo");
        assertEquals(Action.NONE, w.sample(frozen(10_500, 10_000, 100)).action());
        assertEquals(Action.NUDGE, w.sample(frozen(13_500, 10_000, 100)).action(), "empurrão disponível de novo");
    }
}
