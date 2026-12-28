package br.com.palco.media;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regras do player armado (cue): o vídeo carregado e pausado no player do
 * show só é aproveitado quando o pedido é exatamente o mesmo — mesmo vídeo,
 * do início, na mesma altura e no mesmo modo de quadro, com o relay são.
 */
class CueRulesTest {

    private static boolean matches(String cuedId, String wantedId, long wantedMs, int cuedHeight,
                                   int wantedHeight, boolean cuedFrame, boolean frame, boolean relayOk) {
        return PlaybackService.cueMatches(cuedId, wantedId, wantedMs, cuedHeight, wantedHeight,
                cuedFrame, frame, relayOk);
    }

    @Test
    void mesmoVideoDoInicioMesmaAlturaEMesmoModoAproveita() {
        assertTrue(matches("abc12345678", "abc12345678", 0, 1080, 1080, true, true, true));
    }

    @Test
    void outroVideoNaoAproveita() {
        assertFalse(matches("abc12345678", "xyz98765432", 0, 1080, 1080, true, true, true));
        assertFalse(matches(null, "abc12345678", 0, 1080, 1080, true, true, true));
    }

    @Test
    void pedidoComPontoDePartidaNaoAproveita() {
        assertFalse(matches("abc12345678", "abc12345678", 1, 1080, 1080, true, true, true));
        assertFalse(matches("abc12345678", "abc12345678", 30_000, 1080, 1080, true, true, true));
    }

    @Test
    void alturaDiferenteNaoAproveita() {
        // O player armado carregou noutra resolução: trocar exigiria recarregar.
        assertFalse(matches("abc12345678", "abc12345678", 0, 720, 1080, true, true, true));
    }

    @Test
    void modoDeQuadroDiferenteNaoAproveita() {
        assertFalse(matches("abc12345678", "abc12345678", 0, 1080, 1080, false, true, true));
        assertFalse(matches("abc12345678", "abc12345678", 0, 1080, 1080, true, false, true));
    }

    @Test
    void relayComErroNaoAproveita() {
        // Se o link do cue caiu antes do clique, o show resolve de novo.
        assertFalse(matches("abc12345678", "abc12345678", 0, 1080, 1080, true, true, false));
    }
}
