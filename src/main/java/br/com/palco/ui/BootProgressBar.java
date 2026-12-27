package br.com.palco.ui;

/**
 * Estado puro da barra de progresso do splash: fração de 0 a 1 → largura do
 * preenchimento dentro do trilho e texto da porcentagem. Não usa JavaFX para
 * poder ser testado diretamente.
 */
public final class BootProgressBar {
    /** Largura do trilho da barra, em pixels. */
    public static final double WIDTH = 300;

    private double fraction;

    /** Define a fração concluída; valores fora de 0..1 são limitados (NaN vira 0). */
    public void setFraction(double value) {
        fraction = clamp(value);
    }

    public double fraction() {
        return fraction;
    }

    /** Largura (px) do preenchimento laranja dentro do trilho de {@link #WIDTH}. */
    public double fillWidth() {
        return WIDTH * fraction;
    }

    /** Porcentagem arredondada para inteiro, de "0%" a "100%". */
    public String percentText() {
        return Math.round(fraction * 100) + "%";
    }

    /** Limita a fração a 0..1; NaN e valores negativos viram 0, acima de 1 vira 1. */
    public static double clamp(double value) {
        if (Double.isNaN(value) || value < 0) {
            return 0;
        }
        if (value > 1) {
            return 1;
        }
        return value;
    }
}
