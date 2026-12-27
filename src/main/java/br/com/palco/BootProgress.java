package br.com.palco;

/**
 * Avisa o splash o que está sendo carregado: a fração concluída (0 a 1) e a
 * etapa atual, em texto. Pode ser chamado de qualquer thread.
 */
@FunctionalInterface
public interface BootProgress {
    /** Progresso que não mostra nada (usado quando o app é criado sem splash, ex.: testes). */
    BootProgress NONE = (fraction, message) -> { };

    /**
     * @param fraction fração concluída do carregamento, de 0 a 1
     * @param message  o que está sendo carregado agora (ex.: "Restaurando a fila…")
     */
    void update(double fraction, String message);
}
