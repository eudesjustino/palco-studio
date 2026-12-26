package br.com.palco.core;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProcessRunnerTest {

    private static final boolean WINDOWS =
            System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");

    /** Comando que demora alguns segundos em qualquer sistema. */
    private static List<String> demorado() {
        return WINDOWS
                ? List.of("cmd", "/c", "ping -n 10 127.0.0.1 > nul")
                : List.of("sleep", "10");
    }

    @Test
    void capturaSaidaEcodigo() throws Exception {
        List<String> cmd = WINDOWS ? List.of("cmd", "/c", "echo oi") : List.of("echo", "oi");
        ProcessResult result = new ProcessRunner().run(cmd, Duration.ofSeconds(20));
        assertEquals(0, result.exitCode());
        assertTrue(result.stdout().contains("oi"), result.stdout());
        assertFalse(result.timedOut());
    }

    @Test
    void cancelaProcessoEmAndamento() {
        ProcessRunner runner = new ProcessRunner();
        AtomicBoolean cancelado = new AtomicBoolean(false);
        long start = System.currentTimeMillis();
        Thread gatilho = Thread.ofVirtual().start(() -> {
            try {
                Thread.sleep(300);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            cancelado.set(true);
        });
        assertThrows(ProcessRunner.CancelledException.class,
                () -> runner.run(demorado(), Duration.ofSeconds(30), cancelado::get));
        long gasto = System.currentTimeMillis() - start;
        assertTrue(gasto < 5000, "cancelamento deveria ser imediato, levou " + gasto + " ms");
        gatilho.interrupt();
    }

    @Test
    void respeitaTempoLimite() throws Exception {
        ProcessResult result = new ProcessRunner()
                .run(demorado(), Duration.ofMillis(600), () -> false);
        assertTrue(result.timedOut());
        assertTrue(result.elapsedMs() < 6000, "levou " + result.elapsedMs() + " ms");
    }
}
