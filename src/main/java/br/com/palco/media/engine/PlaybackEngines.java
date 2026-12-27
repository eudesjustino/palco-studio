package br.com.palco.media.engine;

import java.util.Locale;

/**
 * Escolha do motor de vídeo.
 *
 * <p>O motor de produção é a libmpv. O VLC fica como reserva: se a libmpv não
 * estiver instalada (ou a preferência do operador for VLC), o app usa o VLC;
 * se só a libmpv existir, usa a libmpv mesmo com a preferência em VLC. A
 * escolha é feita uma vez na abertura do aplicativo (Administração → Motor de
 * vídeo).</p>
 */
public final class PlaybackEngines {
    public static final String AUTO = "auto";
    public static final String MPV = "mpv";
    public static final String VLC = "vlc";

    public enum Kind {
        MPV, VLC
    }

    private PlaybackEngines() {
    }

    /** Normaliza a preferência gravada nas configurações: {@code auto}, {@code mpv} ou {@code vlc}. */
    public static String normalize(String preference) {
        if (preference == null) {
            return AUTO;
        }
        String p = preference.trim().toLowerCase(Locale.ROOT);
        return p.equals(MPV) || p.equals(VLC) ? p : AUTO;
    }

    /**
     * Motor a usar dadas a preferência e a disponibilidade de cada biblioteca.
     * Em {@code auto} a libmpv tem prioridade (motor de produção) e o VLC é a
     * reserva; uma preferência explícita cede lugar à outra biblioteca quando a
     * preferida não está disponível (o app nunca fica sem motor se houver um).
     */
    public static Kind choose(String preference, boolean mpvAvailable, boolean vlcAvailable) {
        String pref = normalize(preference);
        if (MPV.equals(pref)) {
            if (mpvAvailable) {
                return Kind.MPV;
            }
            return Kind.VLC;
        }
        if (VLC.equals(pref)) {
            if (vlcAvailable) {
                return Kind.VLC;
            }
            return Kind.MPV;
        }
        if (mpvAvailable) {
            return Kind.MPV;
        }
        return Kind.VLC;
    }
}
