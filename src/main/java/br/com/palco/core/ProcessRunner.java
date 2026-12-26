package br.com.palco.core;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * Executa processos externos com captura simultânea de stdout/stderr e timeout.
 *
 * <p>Também aceita um sinal de cancelamento: quando o pedido que iniciou o
 * processo é substituído por outro (o operador escolheu outro vídeo), o
 * processo é encerrado na hora e {@link CancelledException} é lançada, em vez
 * de continuar consumindo rede e processador até o tempo limite.</p>
 */
public final class ProcessRunner {
    /** Lançada quando a execução foi descartada porque outro pedido tomou o lugar. */
    public static final class CancelledException extends RuntimeException {
        public CancelledException() {
            super("Execução cancelada");
        }
    }

    public ProcessResult run(List<String> command, Duration timeout) throws IOException, InterruptedException {
        return run(command, timeout, () -> false);
    }

    /**
     * @param cancelled consultado a cada 50 ms; quando devolver {@code true} o
     *                  processo é encerrado e {@link CancelledException} é lançada
     */
    public ProcessResult run(List<String> command, Duration timeout, BooleanSupplier cancelled)
            throws IOException, InterruptedException {
        long start = System.currentTimeMillis();
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.redirectErrorStream(false);
        pb.environment().put("PYTHONIOENCODING", "utf-8");
        pb.environment().put("PYTHONUTF8", "1");
        Process process = pb.start();

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        Thread tOut = Thread.ofVirtual().name("palco-proc-out").start(() -> drain(process.getInputStream(), out));
        Thread tErr = Thread.ofVirtual().name("palco-proc-err").start(() -> drain(process.getErrorStream(), err));

        long deadline = System.nanoTime() + Math.max(1, timeout.toMillis()) * 1_000_000L;
        boolean finished = false;
        boolean timedOut = false;
        boolean wasCancelled = false;
        while (!(finished = process.waitFor(50, TimeUnit.MILLISECONDS))) {
            if (cancelled != null && cancelled.getAsBoolean()) {
                wasCancelled = true;
                break;
            }
            if (System.nanoTime() >= deadline) {
                timedOut = true;
                break;
            }
        }
        if (!finished) {
            process.destroy();
            if (!process.waitFor(2, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                process.waitFor(2, TimeUnit.SECONDS);
            }
        }
        tOut.join(2000);
        tErr.join(2000);
        if (wasCancelled) {
            throw new CancelledException();
        }
        int exit = finished ? process.exitValue() : (process.isAlive() ? -1 : process.exitValue());
        return new ProcessResult(
                exit,
                out.toString(StandardCharsets.UTF_8),
                err.toString(StandardCharsets.UTF_8),
                timedOut,
                System.currentTimeMillis() - start
        );
    }

    private static void drain(InputStream in, ByteArrayOutputStream target) {
        byte[] buffer = new byte[8192];
        try (in) {
            int read;
            while ((read = in.read(buffer)) != -1) {
                synchronized (target) {
                    target.write(buffer, 0, read);
                }
            }
        } catch (IOException ignored) {
            // processo encerrado
        }
    }
}
