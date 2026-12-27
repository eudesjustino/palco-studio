package br.com.palco.core;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;

/**
 * Tentativas automáticas para ações de rede (HTTP e downloads).
 *
 * <p>Toda ação de rede do Palco passa por aqui: se a conexão cair, o servidor
 * responder 429/5xx ou a resposta chegar incompleta, a ação é repetida com uma
 * espera crescente (com pequena variação aleatória). Só depois de esgotar as
 * tentativas o erro é devolvido a quem pediu — e aí a tela mostra a mesma
 * mensagem de falha de sempre.</p>
 */
public final class Net {
    /** Quantas vezes uma ação de rede é tentada (a primeira + 2 novas). */
    public static final int ATTEMPTS = 3;
    /** Esperas entre tentativas, em ms. Os testes trocam por zeros para não esperar. */
    static long[] backoffMs = {500, 1_500, 3_000};
    /** Variação aleatória somada à espera (evita repetir tudo no mesmo instante). */
    static int jitterMs = 250;

    private Net() {
    }

    /** Uma ação de rede que pode falhar e ser repetida. */
    public interface Attempt<T> {
        T run() throws IOException, InterruptedException;
    }

    /** Falha definitiva (ex.: HTTP 404): repetir não resolve, o erro sai na hora. */
    public static final class PermanentException extends IOException {
        public PermanentException(String message) {
            super(message);
        }
    }

    /** Status em que vale a pena tentar de novo (servidor ocupado, tempo esgotado, limite de taxa). */
    public static boolean isTransient(int statusCode) {
        return statusCode == 408 || statusCode == 425 || statusCode == 429 || statusCode >= 500;
    }

    public static <T> T retry(String what, Attempt<T> attempt) throws IOException, InterruptedException {
        return retry(what, ATTEMPTS, null, attempt);
    }

    /** Como {@link #retry(String, Attempt)}, avisando {@code onRetry} a cada nova tentativa. */
    public static <T> T retry(String what, Consumer<String> onRetry, Attempt<T> attempt)
            throws IOException, InterruptedException {
        return retry(what, ATTEMPTS, onRetry, attempt);
    }

    /**
     * Executa {@code attempt} até dar certo ou esgotar as tentativas.
     *
     * @param what    descrição curta para o log (ex.: "baixar QuickJS v0.19.0")
     * @param onRetry recebe um aviso a cada nova tentativa (pode ser {@code null})
     */
    public static <T> T retry(String what, int attempts, Consumer<String> onRetry, Attempt<T> attempt)
            throws IOException, InterruptedException {
        int total = Math.max(1, attempts);
        IOException last = null;
        for (int i = 1; i <= total; i++) {
            try {
                return attempt.run();
            } catch (InterruptedException e) {
                throw e;
            } catch (PermanentException e) {
                Diag.log("net", what + ": " + e.getMessage() + " (não adianta tentar de novo)");
                throw e;
            } catch (IOException e) {
                last = e;
                if (i >= total) {
                    break;
                }
                long wait = backoff(i);
                String reason = reason(e);
                Diag.log("net", what + ": tentativa " + i + " de " + total + " falhou (" + reason
                        + "); nova tentativa em " + wait + " ms");
                if (onRetry != null) {
                    try {
                        onRetry.accept("Tentando de novo (" + (i + 1) + " de " + total + "): " + reason);
                    } catch (RuntimeException ignored) {
                    }
                }
                if (wait > 0) {
                    Thread.sleep(wait);
                }
            }
        }
        throw last == null ? new IOException("Falha de rede") : last;
    }

    /**
     * Envia a requisição HTTP com novas tentativas: status 2xx é sucesso;
     * queda de conexão, 408, 429 e 5xx são repetidos; os demais status (404,
     * 403…) encerram na hora com {@link PermanentException}.
     */
    public static <T> HttpResponse<T> send(HttpClient client, HttpRequest request, HttpResponse.BodyHandler<T> handler)
            throws IOException, InterruptedException {
        return send(client, request, handler, ATTEMPTS, null);
    }

    public static <T> HttpResponse<T> send(HttpClient client, HttpRequest request, HttpResponse.BodyHandler<T> handler,
                                           int attempts, Consumer<String> onRetry)
            throws IOException, InterruptedException {
        String what = request.method() + " " + request.uri().getHost() + request.uri().getPath();
        return retry(what, attempts, onRetry, () -> {
            HttpResponse<T> response = client.send(request, handler);
            int code = response.statusCode();
            if (code >= 200 && code < 300) {
                return response;
            }
            closeQuietly(response.body());
            if (isTransient(code)) {
                throw new IOException("o servidor respondeu HTTP " + code);
            }
            throw new PermanentException("o servidor respondeu HTTP " + code);
        });
    }

    static long backoff(int attempt) {
        long[] table = backoffMs;
        long base = table.length == 0 ? 0 : table[Math.min(attempt - 1, table.length - 1)];
        int jitter = jitterMs <= 0 ? 0 : ThreadLocalRandom.current().nextInt(jitterMs + 1);
        return base + jitter;
    }

    private static void closeQuietly(Object body) {
        if (body instanceof AutoCloseable closeable) {
            try {
                closeable.close();
            } catch (Exception ignored) {
            }
        }
    }

    /** Texto curto e legível para uma falha de rede (nunca "null"). */
    public static String reason(Throwable e) {
        String m = e.getMessage();
        if (m == null || m.isBlank()) {
            String name = e.getClass().getSimpleName();
            if (e instanceof java.net.ConnectException) {
                return "sem conexão com a internet (" + name + ")";
            }
            if (e instanceof java.net.UnknownHostException) {
                return "endereço não encontrado — verifique a internet e o DNS (" + name + ")";
            }
            if (e instanceof java.net.http.HttpTimeoutException) {
                return "tempo esgotado (" + name + ")";
            }
            return name;
        }
        return m.length() > 120 ? m.substring(0, 120) + "…" : m;
    }
}
