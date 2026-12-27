package br.com.palco.media;

/**
 * Fade-out do fim do vídeo: nos últimos instantes da mídia o som e a imagem
 * caem suavemente até zero, para o vídeo terminar sem corte seco.
 *
 * <p>A conta é a mesma para o volume (aplicado no player, em
 * {@link PlayerSession}) e para o escurecimento da imagem (aplicado nas telas
 * que mostram o vídeo: telão, aba Ao vivo, prévia e espelho).</p>
 */
public final class FadeOut {
    /** Duração padrão do fade (ms); pode ser trocada com -Dpalco.fadeOutMs=N. */
    public static final long DEFAULT_MILLIS = Math.max(0L, Long.getLong("palco.fadeOutMs", 1500L));

    /**
     * Duração em uso (ms), definida na Administração ("Fade-out no fim dos
     * vídeos"). 0 desliga o fade. Vale para o próximo fade calculado.
     */
    private static volatile long defaultMillis = DEFAULT_MILLIS;

    private FadeOut() {
    }

    /** Duração atual do fade-out do fim dos vídeos, em milissegundos (0 desliga). */
    public static long defaultMillis() {
        return defaultMillis;
    }

    /** Troca a duração do fade-out (Administração); 0 desliga; máximo 10 s. */
    public static void setDefaultMillis(long millis) {
        defaultMillis = Math.max(0L, Math.min(10_000L, millis));
    }

    /**
     * Fração do volume/imagem que vale em {@code positionMillis} de uma mídia
     * de {@code lengthMillis}: 1.0 até começar o fade e daí caindo em linha
     * reta até 0.0 no fim. O fade nunca passa da metade da mídia (clipes
     * curtos) e, sem duração conhecida, vale 1.0.
     */
    public static double factor(long positionMillis, long lengthMillis, long fadeMillis) {
        if (fadeMillis <= 0 || lengthMillis <= 0 || positionMillis <= 0) {
            return 1.0;
        }
        long fade = Math.min(fadeMillis, Math.max(1L, lengthMillis / 2));
        long start = lengthMillis - fade;
        if (positionMillis <= start) {
            return 1.0;
        }
        if (positionMillis >= lengthMillis) {
            return 0.0;
        }
        return Math.max(0.0, Math.min(1.0, 1.0 - (double) (positionMillis - start) / (double) fade));
    }

    /** Escurecimento da imagem para o mesmo ponto: 0 = imagem normal, 1 = preta. */
    public static double dim(long positionMillis, long lengthMillis, long fadeMillis) {
        return 1.0 - factor(positionMillis, lengthMillis, fadeMillis);
    }

    /** Volume do VLC (0..100) já com o fade aplicado. */
    public static int volume(int desiredVolume, double factor) {
        int base = Math.max(0, Math.min(100, desiredVolume));
        double f = Math.max(0.0, Math.min(1.0, factor));
        return (int) Math.round(base * f);
    }

    /** Duração do fade que cabe numa mídia de {@code lengthMillis} (nunca mais que a metade). */
    public static long span(long lengthMillis, long fadeMillis) {
        if (fadeMillis <= 0 || lengthMillis <= 0) {
            return 0L;
        }
        return Math.min(fadeMillis, Math.max(1L, lengthMillis / 2));
    }
}
