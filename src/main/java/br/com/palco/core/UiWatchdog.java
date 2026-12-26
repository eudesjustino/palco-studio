package br.com.palco.core;

import javafx.application.Platform;

import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Vigia da thread da interface (JavaFX Application Thread).
 *
 * <p>A cada meio segundo agenda um "batimento" na thread da interface e mede
 * quanto tempo ele levou para rodar. Se a interface ficar sem responder (uma
 * janela que não redesenha, um clique que não reage) por mais de
 * {@link #STALL_MS}, grava no log de diagnóstico o estado das threads da
 * interface — a da aplicação e a de renderização —, com a pilha de chamadas,
 * para saber exatamente onde o app travou. Também registra quando ela voltou.</p>
 *
 * <p>É um fio daemon leve: um batimento a cada 500 ms, sem custo perceptível.</p>
 */
public final class UiWatchdog {
    private static final long BEAT_MS = 500;
    /** Atraso que já é sentido como lentidão. */
    private static final long WARN_MS = 1_500;
    /** Sem executar nenhum batimento por este tempo = interface travada. */
    private static final long STALL_MS = 3_000;
    /** Intervalo mínimo entre duas fotografias das threads durante um travamento. */
    private static final long DUMP_EVERY_MS = 5_000;
    private static final int MAX_FRAMES = 14;

    private static volatile boolean started;

    private UiWatchdog() {
    }

    public static void start() {
        if (started) {
            return;
        }
        started = true;
        Thread thread = new Thread(UiWatchdog::loop, "palco-ui-watchdog");
        thread.setDaemon(true);
        thread.start();
    }

    private static void loop() {
        AtomicLong pendingSince = new AtomicLong(-1);
        long stalledSince = 0;
        long lastDump = 0;
        while (true) {
            try {
                Thread.sleep(BEAT_MS);
            } catch (InterruptedException e) {
                return;
            }
            long now = System.nanoTime();
            if (pendingSince.get() < 0) {
                final long scheduledAt = now;
                pendingSince.set(scheduledAt);
                try {
                    Platform.runLater(() -> {
                        pendingSince.set(-1);
                        long lagMs = (System.nanoTime() - scheduledAt) / 1_000_000L;
                        if (lagMs >= WARN_MS) {
                            Diag.log("ui", "Interface demorou " + lagMs + " ms para responder");
                        }
                    });
                } catch (IllegalStateException notStarted) {
                    // JavaFX ainda não iniciou: tenta de novo no próximo ciclo
                    pendingSince.set(-1);
                }
            }
            long scheduled = pendingSince.get();
            long waitingMs = scheduled < 0 ? 0 : (now - scheduled) / 1_000_000L;
            if (waitingMs >= STALL_MS) {
                if (stalledSince == 0) {
                    stalledSince = now;
                }
                if (now - lastDump >= DUMP_EVERY_MS * 1_000_000L) {
                    lastDump = now;
                    Diag.log("ui", "Interface travada há " + waitingMs + " ms. "
                            + describe("JavaFX Application Thread") + " || " + describe("QuantumRenderer"));
                }
            } else if (stalledSince != 0) {
                Diag.log("ui", "Interface voltou a responder após " + (now - stalledSince) / 1_000_000L + " ms travada");
                stalledSince = 0;
            }
        }
    }

    /** Pilha resumida de uma thread (ou das threads cujo nome começa com o prefixo). */
    private static String describe(String namePrefix) {
        try {
            for (Map.Entry<Thread, StackTraceElement[]> entry : Thread.getAllStackTraces().entrySet()) {
                Thread thread = entry.getKey();
                if (!thread.getName().startsWith(namePrefix)) {
                    continue;
                }
                StackTraceElement[] frames = entry.getValue();
                StringBuilder text = new StringBuilder();
                text.append(thread.getName()).append(" [").append(thread.getState()).append("]: ");
                int limit = Math.min(MAX_FRAMES, frames.length);
                for (int i = 0; i < limit; i++) {
                    if (i > 0) {
                        text.append(" <- ");
                    }
                    text.append(frames[i].toString());
                }
                return text.toString();
            }
        } catch (RuntimeException ignored) {
            // diagnóstico best-effort
        }
        return namePrefix + ": (não encontrada)";
    }
}
