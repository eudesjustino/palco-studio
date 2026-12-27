package br.com.palco.media.engine;

import br.com.palco.core.AppSettings;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Escolha do motor de vídeo (libmpv de produção, VLC de reserva) e a preferência nas configurações. */
class PlaybackEnginesTest {

    @Test
    void automaticoPrefereLibmpv() {
        assertEquals(PlaybackEngines.Kind.MPV, PlaybackEngines.choose("auto", true, true));
        assertEquals(PlaybackEngines.Kind.MPV, PlaybackEngines.choose(null, true, false));
        assertEquals(PlaybackEngines.Kind.VLC, PlaybackEngines.choose("auto", false, true));
        assertEquals(PlaybackEngines.Kind.VLC, PlaybackEngines.choose("", false, true));
    }

    @Test
    void preferenciaExplicitaCedeLugarQuandoABibliotecaFalta() {
        assertEquals(PlaybackEngines.Kind.MPV, PlaybackEngines.choose("mpv", true, true));
        assertEquals(PlaybackEngines.Kind.VLC, PlaybackEngines.choose("mpv", false, true), "sem libmpv cai no VLC");
        assertEquals(PlaybackEngines.Kind.VLC, PlaybackEngines.choose("vlc", true, true));
        assertEquals(PlaybackEngines.Kind.MPV, PlaybackEngines.choose("vlc", true, false), "sem VLC cai na libmpv");
    }

    @Test
    void normalizaPreferencia() {
        assertEquals("auto", PlaybackEngines.normalize(null));
        assertEquals("auto", PlaybackEngines.normalize("qualquer"));
        assertEquals("mpv", PlaybackEngines.normalize(" MPV "));
        assertEquals("vlc", PlaybackEngines.normalize("Vlc"));
    }

    @Test
    void configuracaoGuardaEMigraOMotor() {
        AppSettings s = new AppSettings();
        assertEquals("auto", s.videoEngine, "padrão: automático (libmpv)");
        s.videoEngine = "MPV";
        s.validate();
        assertEquals("mpv", s.videoEngine);
        s.videoEngine = "desconhecido";
        s.validate();
        assertEquals("auto", s.videoEngine);
        AppSettings copy = s.copy();
        assertEquals(s.videoEngine, copy.videoEngine);
        s.videoEngine = "vlc";
        s.validate();
        assertEquals("vlc", s.copy().videoEngine);
        assertFalse(PlaybackEngines.normalize("vlc").equals("mpv"));
        assertTrue(PlaybackEngines.normalize("mpv").equals("mpv"));
    }
}
