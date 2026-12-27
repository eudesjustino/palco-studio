package br.com.palco.media;

import java.util.Locale;

/**
 * Estratégia de acesso ao link do vídeo usada numa resolução do yt-dlp.
 *
 * <p>O plano padrão ({@link #STANDARD}) é o que sempre foi usado: o yt-dlp
 * escolhe sozinho os clientes do YouTube e usa o arquivo de cookies automático
 * do Palco (quando existe). Quando o servidor de vídeo recusa o link
 * (HTTP 403/410), o Palco repete a resolução com outros planos, nesta ordem:
 * primeiro renovando os cookies do navegador ({@link #cookies()}) e depois
 * pedindo outro cliente do YouTube ({@link #client(String)}), sem o cliente que
 * costuma ser recusado.</p>
 *
 * @param refreshCookies reexporta os cookies do navegador antes de chamar o yt-dlp
 * @param playerClient   valor de {@code --extractor-args youtube:player_client=…}
 *                       (vazio = escolha padrão do yt-dlp)
 */
public record AccessPlan(boolean refreshCookies, String playerClient) {

    /** Plano padrão: clientes escolhidos pelo yt-dlp, sem reexportar cookies. */
    public static final AccessPlan STANDARD = new AccessPlan(false, "");

    public AccessPlan {
        playerClient = playerClient == null ? "" : playerClient.trim();
    }

    /** Renova os cookies do navegador (arquivo automático do Palco) e resolve de novo. */
    public static AccessPlan cookies() {
        return new AccessPlan(true, "");
    }

    /** Pede ao yt-dlp outro cliente do YouTube ({@code --extractor-args youtube:player_client=…}). */
    public static AccessPlan client(String client) {
        return new AccessPlan(false, client);
    }

    public boolean customClient() {
        return !playerClient.isEmpty();
    }

    public boolean standard() {
        return !refreshCookies && !customClient();
    }

    /** Texto curto para o log: o que este plano faz de diferente. */
    public String label() {
        if (customClient()) {
            return "outro cliente do YouTube (" + playerClient + ")";
        }
        if (refreshCookies) {
            return "os cookies do navegador renovados";
        }
        return "o acesso padrão";
    }

    /** Sufixo da chave de cache (vazio no plano padrão). */
    public String slug() {
        if (customClient()) {
            return "cli-" + playerClient.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "_");
        }
        return refreshCookies ? "cookies" : "";
    }
}
