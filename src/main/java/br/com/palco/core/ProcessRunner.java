package br.com.palco.core;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Executa processos externos com captura simultânea de stdout/stderr e timeout.
 */
public final class ProcessRunner {
    public ProcessResult run(List<String> command, Duration timeout) throws IOException, InterruptedException {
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

        boolean finished = process.waitFor(Math.max(1, timeout.toMillis()), TimeUnit.MILLISECONDS);
        boolean timedOut = false;
        if (!finished) {
            timedOut = true;
            process.destroy();
            if (!process.waitFor(2, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                process.waitFor(2, TimeUnit.SECONDS);
            }
        }
        tOut.join(2000);
        tErr.join(2000);
        int exit = timedOut && process.isAlive() ? -1 : process.exitValue();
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
