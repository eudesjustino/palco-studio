package br.com.palco.media.session;

/**
 * Estados de uma <b>sessão de mídia</b> — um vídeo pedido para a prévia do
 * operador ou para a tela do show (Fase E).
 *
 * <p>A sessão nasce quando o operador pede o vídeo ({@link #RESOLVING}) e
 * caminha até um estado final ({@link #FAILED} ou {@link #ENDED}), passando
 * por {@link #OPENING} (player criado, esperando o primeiro quadro),
 * {@link #PLAYING}, {@link #PAUSED} e {@link #RECOVERING} (tentativa de
 * recuperação: troca de formato, troca de qualidade ou congelamento).</p>
 */
public enum MediaState {
    IDLE("sem sessão"),
    RESOLVING("resolvendo o link"),
    OPENING("abrindo o player"),
    PLAYING("tocando"),
    PAUSED("pausada"),
    RECOVERING("recuperando"),
    FAILED("falhou"),
    ENDED("encerrada");

    private final String label;

    MediaState(String label) {
        this.label = label;
    }

    /** Rótulo em pt-BR para a tela e o diagnóstico. */
    public String label() {
        return label;
    }

    /** A sessão ainda vai tocar (ou está tocando): pedido em andamento. */
    public boolean active() {
        return this == RESOLVING || this == OPENING || this == PLAYING || this == PAUSED || this == RECOVERING;
    }

    /** Estado final: a sessão não muda mais. */
    public boolean terminal() {
        return this == FAILED || this == ENDED;
    }
}
