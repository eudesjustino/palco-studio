package br.com.palco.media.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

/**
 * Sessão de mídia única e máquina de estados (Fase E): estados, transições
 * permitidas e inesperadas, handoff da prévia para o show, histórico limitado,
 * resumo e histórico em texto e isolamento do listener.
 */
class MediaSessionTest {

    /** Relógio controlado pelo teste. */
    private final AtomicLong clock = new AtomicLong(1_000_000L);

    private MediaSession begin(MediaSession.Listener listener) {
        return MediaSession.begin("s1", "prévia", "vidNORMAL01", "Vídeo de teste", clock::get, listener);
    }

    @Test
    void beginAbreEmResolving() {
        MediaSession s = begin(null);
        assertEquals("s1", s.id());
        assertEquals("prévia", s.screen());
        assertEquals("vidNORMAL01", s.videoId());
        assertEquals("Vídeo de teste", s.title());
        assertEquals(MediaState.RESOLVING, s.state());
        assertTrue(s.isActive());
        assertEquals(1_000_000L, s.startedAtMs());
        assertEquals(1_000_000L, s.stateSinceMs());
        assertEquals(-1, s.firstFrameAtMs());
        assertEquals(-1, s.startMillis());
        assertEquals(0, s.unexpected());
        assertEquals(1, s.history().size());
        assertEquals(MediaState.IDLE, s.history().get(0).from());
        assertEquals(MediaState.RESOLVING, s.history().get(0).to());
        assertEquals("pedido recebido", s.history().get(0).reason());
        assertTrue(s.history().get(0).expected());
    }

    @Test
    void caminhoNormalAteTocar() {
        MediaSession s = begin(null);
        clock.set(1_000_100L);
        assertTrue(s.to(MediaState.OPENING, "player aberto"));
        assertTrue(s.to(MediaState.PLAYING, "começou a tocar"));
        assertEquals(1_000_100L, s.firstFrameAtMs());
        assertEquals(100, s.startMillis());
        assertTrue(s.to(MediaState.PAUSED, "pausada"));
        assertFalse(s.isActive() && s.state() == MediaState.PLAYING);
        assertTrue(s.to(MediaState.PLAYING, "retomou"));
        assertEquals(1_000_100L, s.firstFrameAtMs(), "o primeiro quadro não muda ao retomar");
        assertTrue(s.to(MediaState.ENDED, "fim do vídeo"));
        assertFalse(s.isActive());
        assertEquals(0, s.unexpected());
        assertEquals(6, s.history().size());
    }

    @Test
    void mesmaTransicaoNaoFazNada() {
        MediaSession s = begin(null);
        int before = s.history().size();
        assertFalse(s.to(MediaState.RESOLVING, "de novo"));
        assertFalse(s.to(null, "nada"));
        assertEquals(before, s.history().size());
        assertEquals(0, s.unexpected());
    }

    @Test
    void transicaoForaDaTabelaEhRegistradaEContada() {
        MediaSession s = begin(null);
        // RESOLVING → PLAYING não está na tabela (falta OPENING).
        assertFalse(s.to(MediaState.PLAYING, "atalho"));
        assertEquals(MediaState.PLAYING, s.state(), "o estado muda mesmo assim, para não esconder o problema");
        assertEquals(1, s.unexpected());
        MediaSession.Change last = s.history().get(s.history().size() - 1);
        assertFalse(last.expected());
        assertEquals(MediaState.RESOLVING, last.from());
        assertEquals(MediaState.PLAYING, last.to());
        assertTrue(s.summary().contains("1 inesperada"), s.summary());
        assertTrue(s.historyText().contains("[transição inesperada]"), s.historyText());
    }

    @Test
    void endedEhAceitoDeQualquerEstadoAtivo() {
        for (MediaState from : new MediaState[]{MediaState.RESOLVING, MediaState.OPENING, MediaState.PLAYING,
                MediaState.PAUSED, MediaState.RECOVERING, MediaState.FAILED}) {
            assertTrue(MediaSession.allowed(from, MediaState.ENDED), from + " → ENDED");
        }
        assertFalse(MediaSession.allowed(MediaState.ENDED, MediaState.ENDED));
        assertFalse(MediaSession.allowed(MediaState.ENDED, MediaState.PLAYING));
    }

    @Test
    void failedNaoVoltaATocar() {
        MediaSession s = begin(null);
        assertTrue(s.to(MediaState.FAILED, "link recusado"));
        assertFalse(s.isActive());
        assertTrue(s.state().terminal());
        // Sair de FAILED não está na tabela: a tentativa é registrada como inesperada.
        assertFalse(s.to(MediaState.PLAYING, "tocando"));
        assertEquals(MediaState.PLAYING, s.state(), "o estado muda mesmo assim, para não esconder o problema");
        assertEquals(1, s.unexpected());
        // Só o encerramento é aceito depois de falhar.
        MediaSession t = begin(null);
        assertTrue(t.to(MediaState.FAILED, "link recusado"));
        assertTrue(t.to(MediaState.ENDED, "aviso fechado"));
        assertEquals(MediaState.ENDED, t.state());
        assertEquals(0, t.unexpected(), "FAILED → ENDED é permitido");
        assertFalse(t.to(MediaState.ENDED, "de novo"));
        assertFalse(t.to(MediaState.PLAYING, "tocando de novo"));
        assertEquals(1, t.unexpected(), "sair de ENDED é inesperado");
    }

    @Test
    void recoveringVoltaATocarEPodeTrocarDeFormato() {
        MediaSession s = begin(null);
        assertTrue(s.to(MediaState.OPENING, "abrindo"));
        assertTrue(s.to(MediaState.PLAYING, "tocando"));
        assertTrue(s.to(MediaState.RECOVERING, "congelou"));
        assertTrue(s.to(MediaState.PLAYING, "voltou a tocar"));
        assertTrue(s.to(MediaState.RECOVERING, "congelou de novo"));
        assertTrue(s.to(MediaState.OPENING, "reabrindo o stream"));
        assertTrue(s.to(MediaState.PLAYING, "tocando"));
        assertEquals(0, s.unexpected());
        // RECOVERING também pode ir para PAUSED (o operador pausou durante a recuperação).
        assertTrue(s.to(MediaState.RECOVERING, "congelou"));
        assertTrue(s.to(MediaState.PAUSED, "pausou"));
    }

    @Test
    void tabelaCompletaDeTransicoes() {
        for (MediaState from : MediaState.values()) {
            for (MediaState to : MediaState.values()) {
                boolean expected = MediaSession.allowed(from, to);
                if (from == to) {
                    assertFalse(expected, from + " → " + to + " (mesmo estado)");
                    continue;
                }
                if (to == MediaState.ENDED) {
                    assertEquals(from != MediaState.ENDED, expected, from + " → ENDED");
                    continue;
                }
                if (from == MediaState.FAILED || from == MediaState.ENDED) {
                    assertFalse(expected, from + " → " + to);
                }
            }
        }
        assertTrue(MediaSession.allowed(MediaState.IDLE, MediaState.RESOLVING));
        assertFalse(MediaSession.allowed(MediaState.IDLE, MediaState.OPENING));
        assertFalse(MediaSession.allowed(MediaState.RESOLVING, MediaState.PAUSED));
        assertTrue(MediaSession.allowed(MediaState.PLAYING, MediaState.OPENING));
        assertFalse(MediaSession.allowed(null, MediaState.PLAYING));
        assertFalse(MediaSession.allowed(MediaState.PLAYING, null));
    }

    @Test
    void handoffMudaATelaEMantemOEstadoEASessao() {
        MediaSession s = begin(null);
        s.to(MediaState.OPENING, "abrindo");
        clock.set(1_000_200L);
        s.to(MediaState.PLAYING, "tocando");
        int before = s.history().size();
        clock.set(1_000_500L);
        s.handoff("show", "o show assumiu o stream da prévia");
        assertEquals("show", s.screen());
        assertEquals("s1", s.id(), "a sessão é a mesma");
        assertEquals(MediaState.PLAYING, s.state(), "o estado não muda no handoff");
        assertEquals(1_000_200L, s.stateSinceMs(), "o tempo no estado continua contando do PLAYING");
        assertEquals(before + 1, s.history().size());
        MediaSession.Change change = s.history().get(before);
        assertEquals(MediaState.PLAYING, change.from());
        assertEquals(MediaState.PLAYING, change.to());
        assertTrue(change.expected());
        assertTrue(change.reason().contains("prévia"), change.reason());
        assertTrue(change.reason().contains("show"), change.reason());
        assertTrue(change.reason().contains("o show assumiu o stream da prévia"), change.reason());
        assertEquals(0, s.unexpected());
        // Depois do handoff o show segue a mesma máquina: PLAYING → OPENING → PLAYING.
        assertTrue(s.to(MediaState.OPENING, "player do show abrindo"));
        assertTrue(s.to(MediaState.PLAYING, "tocando no show"));
        assertTrue(s.summary().contains("· show ·"), s.summary());
        assertTrue(s.historyText().contains("Sessão s1 — show — vidNORMAL01"), s.historyText());
    }

    @Test
    void handoffSemMotivoNaoDeixaDoisPontos() {
        MediaSession s = begin(null);
        s.handoff("show", "  ");
        MediaSession.Change change = s.history().get(s.history().size() - 1);
        assertFalse(change.reason().contains(":"), change.reason());
        assertEquals("passou de prévia para show", change.reason());
    }

    @Test
    void historicoGuardaAsUltimas64Transicoes() {
        MediaSession s = begin(null);
        for (int i = 0; i < 80; i++) {
            s.to(i % 2 == 0 ? MediaState.OPENING : MediaState.PLAYING, "ciclo " + i);
        }
        assertEquals(MediaSession.HISTORY_LIMIT, s.history().size());
        List<MediaSession.Change> history = s.history();
        assertTrue(history.get(history.size() - 1).reason().startsWith("ciclo 79"), history.get(history.size() - 1).reason());
        assertTrue(history.get(0).reason().startsWith("ciclo "), history.get(0).reason());
        assertEquals(64, MediaSession.HISTORY_LIMIT);
    }

    @Test
    void historicoDevolvidoEhCopia() {
        MediaSession s = begin(null);
        List<MediaSession.Change> history = s.history();
        history.clear();
        assertEquals(1, s.history().size());
    }

    @Test
    void resumoMostraEstadoTempoPrimeiroQuadroETransicoes() {
        MediaSession s = begin(null);
        clock.set(1_000_400L);
        s.to(MediaState.OPENING, "abrindo");
        s.to(MediaState.PLAYING, "tocando");
        clock.set(1_012_400L);
        String summary = s.summary();
        assertTrue(summary.startsWith("s1 · prévia · vidNORMAL01 · tocando há 12 s"), summary);
        assertTrue(summary.contains("primeiro quadro em 400 ms"), summary);
        assertTrue(summary.contains("3 transições"), summary);
        assertFalse(summary.contains("inesperada"), summary);

        // Sem tocar ainda, o resumo não fala de primeiro quadro.
        MediaSession other = MediaSession.begin("s2", "show", "", "", () -> 5_000L, null);
        clock.set(5_000L);
        String idle = other.summary();
        assertTrue(idle.contains("resolvendo o link há 0 s"), idle);
        assertFalse(idle.contains("primeiro quadro"), idle);
        assertTrue(idle.contains("· ? ·"), idle);
        assertTrue(idle.contains("1 transição"), idle);
        assertEquals("Sessão s2 — show — ?", other.historyText().lines().findFirst().orElse(""));
    }

    @Test
    void resumoUsaMinutosQuandoPassaDeUmMinuto() {
        MediaSession s = begin(null);
        clock.set(1_000_000L + 125_000L);
        assertTrue(s.summary().contains("há 2 min 5 s"), s.summary());
    }

    @Test
    void historicoEmTextoListaCadaTransicaoComTempoEMotivo() {
        MediaSession s = begin(null);
        clock.set(1_000_435L);
        s.to(MediaState.OPENING, "player aberto");
        clock.set(1_000_900L);
        s.to(MediaState.PLAYING, "começou a tocar");
        String text = s.historyText();
        String[] lines = text.split("\n");
        assertEquals(4, lines.length, text);
        assertEquals("Sessão s1 — prévia — vidNORMAL01 — Vídeo de teste", lines[0]);
        assertTrue(lines[1].contains("+0 ms"), lines[1]);
        assertTrue(lines[1].contains("IDLE → RESOLVING"), lines[1]);
        assertTrue(lines[1].contains("pedido recebido"), lines[1]);
        assertTrue(lines[2].contains("+435 ms"), lines[2]);
        assertTrue(lines[2].contains("RESOLVING → OPENING"), lines[2]);
        assertTrue(lines[2].contains("player aberto"), lines[2]);
        assertTrue(lines[3].contains("+900 ms"), lines[3]);
        assertTrue(lines[3].contains("OPENING → PLAYING"), lines[3]);
        assertTrue(lines[3].contains("começou a tocar"), lines[3]);
    }

    @Test
    void listenerEhAvisadoEmCadaTransicao() {
        List<MediaSession.Change> seen = new ArrayList<>();
        MediaSession s = begin((session, change) -> seen.add(change));
        s.to(MediaState.OPENING, "abrindo");
        s.to(MediaState.PLAYING, "tocando");
        s.handoff("show", "assumiu");
        s.to(MediaState.ENDED, "fim");
        assertEquals(5, seen.size());
        assertEquals(MediaState.RESOLVING, seen.get(0).to());
        assertEquals(MediaState.OPENING, seen.get(1).to());
        assertEquals(MediaState.PLAYING, seen.get(2).to());
        assertEquals(MediaState.PLAYING, seen.get(3).to());
        assertEquals(MediaState.ENDED, seen.get(4).to());
        // O mesmo estado não avisa ninguém.
        s.to(MediaState.ENDED, "de novo");
        assertEquals(5, seen.size());
    }

    @Test
    void excecaoDoListenerNaoAtrapalhaASessao() {
        MediaSession s = begin((session, change) -> {
            throw new IllegalStateException("listener quebrado");
        });
        assertTrue(s.to(MediaState.OPENING, "abrindo"));
        assertTrue(s.to(MediaState.PLAYING, "tocando"));
        assertEquals(MediaState.PLAYING, s.state());
        assertEquals(3, s.history().size());
        assertEquals(0, s.unexpected());
    }

    @Test
    void valoresNulosSaoAceitosSemQuebrar() {
        MediaSession s = MediaSession.begin(null, null, null, null, null, null);
        assertEquals("", s.id());
        assertEquals("", s.screen());
        assertEquals("", s.videoId());
        assertEquals("", s.title());
        assertEquals(MediaState.RESOLVING, s.state());
        assertNotNull(s.summary());
        assertNotNull(s.historyText());
        assertTrue(s.startedAtMs() > 0, "sem relógio injetado usa o relógio do sistema");
    }

    @Test
    void toStringTrazOResumo() {
        MediaSession s = begin(null);
        assertEquals("MediaSession[" + s.summary() + "]", s.toString());
    }

    @Test
    void estadosTemRotuloCategoriaEOrdemDeLeitura() {
        assertEquals("sem sessão", MediaState.IDLE.label());
        assertEquals("resolvendo o link", MediaState.RESOLVING.label());
        assertEquals("abrindo o player", MediaState.OPENING.label());
        assertEquals("tocando", MediaState.PLAYING.label());
        assertEquals("pausada", MediaState.PAUSED.label());
        assertEquals("recuperando", MediaState.RECOVERING.label());
        assertEquals("falhou", MediaState.FAILED.label());
        assertEquals("encerrada", MediaState.ENDED.label());
        for (MediaState state : MediaState.values()) {
            assertFalse(state.label().isBlank(), state.name());
            boolean active = switch (state) {
                case RESOLVING, OPENING, PLAYING, PAUSED, RECOVERING -> true;
                case IDLE, FAILED, ENDED -> false;
            };
            assertEquals(active, state.active(), state.name() + ".active()");
            assertEquals(state == MediaState.FAILED || state == MediaState.ENDED, state.terminal(),
                    state.name() + ".terminal()");
        }
    }
}
