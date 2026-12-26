package br.com.palco;

import javafx.application.Application;

/**
 * Ponto de entrada separado da classe Application para permitir execução
 * a partir de um classpath comum (sem module-path).
 */
public final class Launcher {
    private Launcher() {
    }

    public static void main(String[] args) {
        Application.launch(PalcoApp.class, args);
    }
}
