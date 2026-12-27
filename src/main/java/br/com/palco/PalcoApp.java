package br.com.palco;

import br.com.palco.core.AppSettings;
import br.com.palco.core.UiWatchdog;
import br.com.palco.ui.MainWindow;
import br.com.palco.ui.SplashScreen;
import javafx.animation.PauseTransition;
import javafx.application.Application;
import javafx.application.Platform;
import javafx.geometry.Rectangle2D;
import javafx.scene.Scene;
import javafx.scene.image.Image;
import javafx.stage.Screen;
import javafx.stage.Stage;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.util.List;

/**
 * Aplicativo Palco Studio: mostra uma tela de abertura (splash) enquanto os
 * serviços e a interface são carregados; em seguida abre a tela do operador
 * maximizada no monitor configurado. A tela do show só aparece quando um vídeo
 * é enviado a ela.
 */
public class PalcoApp extends Application {
    /** Espera entre mostrar a etapa no splash e começar o trabalho dela (deixa o quadro ser pintado). */
    private static final double PAINT_DELAY_MS = 35;

    private AppContext ctx;
    private MainWindow window;
    private SplashScreen splash;
    private long bootStartNanos;

    /** Etapa curta do carregamento da interface: de "from" até "to", com o que está sendo feito. */
    private record BootStep(double from, double to, String message, Runnable work) {
    }

    @Override
    public void start(Stage stage) {
        bootStartNanos = System.nanoTime();
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> logError(error));
        try {
            loadFonts();
            splash = new SplashScreen();
            splash.show();
            splash.progress(0.04, "Carregando fontes e ícones…");
        } catch (Throwable t) {
            t.printStackTrace();
        }
        // A criação dos serviços (leitura de configurações, fila e player)
        // acontece fora da thread JavaFX para o splash continuar visível e
        // animado enquanto o app carrega.
        Thread.ofVirtual().name("palco-boot").start(() -> {
            try {
                AppContext created = AppContext.create(this::splashProgress);
                Platform.runLater(() -> {
                    ctx = created;
                    runSteps(stage, uiSteps(stage));
                });
            } catch (Throwable t) {
                Platform.runLater(() -> failBoot(t));
            }
        });
    }

    private void splashProgress(double fraction, String message) {
        SplashScreen current = splash;
        if (current != null) {
            current.progress(fraction, message);
        }
    }

    /**
     * Etapas do carregamento da interface. Cada uma roda numa ida própria à
     * thread do JavaFX: entre uma e outra a thread volta ao laço de eventos, o
     * splash é pintado e a barra de progresso anda — a barra não fica parada
     * durante todo o carregamento.
     */
    private List<BootStep> uiSteps(Stage stage) {
        return List.of(
                new BootStep(0.30, 0.50, "Montando a janela do operador…", () -> window = new MainWindow(ctx, stage)),
                new BootStep(0.50, 0.72, "Carregando o player de vídeo (VLC)…", () -> window.attachPlayback()),
                new BootStep(0.72, 0.84, "Aplicando o tema e os ajustes…", () -> prepareWindow(stage)),
                new BootStep(0.84, 0.97, "Abrindo a janela…", stage::show),
                new BootStep(0.97, 1.00, "Pronto", () -> afterShown(stage)));
    }

    private void runSteps(Stage stage, List<BootStep> steps) {
        if (steps.isEmpty()) {
            return;
        }
        BootStep step = steps.get(0);
        splashProgress(step.from(), step.message());
        // O trabalho só começa depois que o JavaFX pintou a barra e a mensagem
        // desta etapa (um ou dois quadros): sem essa espera o trabalho pesado
        // (o VLC, o show() da janela) bloquearia a thread antes do desenho e o
        // splash ficaria parado na etapa anterior.
        PauseTransition paint = new PauseTransition(javafx.util.Duration.millis(PAINT_DELAY_MS));
        paint.setOnFinished(event -> {
            try {
                step.work().run();
            } catch (Throwable t) {
                failBoot(t);
                return;
            }
            splashProgress(step.to(), step.message());
            runSteps(stage, steps.subList(1, steps.size()));
        });
        paint.play();
    }

    /** Cena, tema, ícone, tamanho e posição da janela do operador (trabalho leve, sem abrir ainda). */
    private void prepareWindow(Stage stage) {
        Scene scene = new Scene(window.getRoot(), 1440, 900);
        var css = getClass().getResource("/br/com/palco/ui/app.css");
        if (css != null) {
            scene.getStylesheets().add(css.toExternalForm());
        }
        // Fundo escuro desde o primeiro quadro: sem isto a janela pisca branca
        // antes de o CSS ser aplicado.
        scene.setFill(javafx.scene.paint.Color.web("#080A0F"));
        stage.setScene(scene);
        stage.setTitle("Palco Studio");
        try (InputStream icon = getClass().getResourceAsStream("/br/com/palco/ui/icon.png")) {
            if (icon != null) {
                stage.getIcons().add(new Image(icon));
            }
        } catch (Exception ignored) {
            // ícone é opcional
        }
        stage.setMinWidth(1180);
        stage.setMinHeight(720);

        AppSettings settings = ctx.settings();
        List<Screen> screens = Screen.getScreens();
        int operatorIndex = Math.max(0, Math.min(settings.operatorScreen, screens.size() - 1));
        Rectangle2D bounds = screens.get(operatorIndex).getBounds();
        double width = Math.min(1440, bounds.getWidth());
        double height = Math.min(900, bounds.getHeight());
        stage.setWidth(width);
        stage.setHeight(height);
        stage.setX(bounds.getMinX() + (bounds.getWidth() - width) / 2.0);
        stage.setY(bounds.getMinY() + (bounds.getHeight() - height) / 2.0);
        stage.setMaximized(settings.operatorMaximized);

        stage.setOnCloseRequest(event -> {
            window.showWindow().hide();
            Platform.exit();
        });
    }

    /** Depois que a janela do operador aparece: fecha o splash, liga o vigia e o trabalho de fundo. */
    private void afterShown(Stage stage) {
        closeSplash();
        // Vigia da thread da interface: registra no log quando (e onde) ela trava.
        UiWatchdog.start();
        // Trabalho que não é necessário para a janela aparecer (aquecimento da
        // busca, verificação do yt-dlp e limpeza de sobras) só começa depois que
        // a tela do operador já está visível.
        PauseTransition settle = new PauseTransition(javafx.util.Duration.millis(350));
        settle.setOnFinished(event -> ctx.startBackgroundWork());
        settle.play();
        System.out.println("[Palco] Pronto em " + (System.nanoTime() - bootStartNanos) / 1_000_000 + " ms");

        AppSettings settings = ctx.settings();
        if (settings.operatorMaximized) {
            List<Screen> screens = Screen.getScreens();
            int operatorIndex = Math.max(0, Math.min(settings.operatorScreen, screens.size() - 1));
            // Em alguns gerenciadores de janelas o pedido de maximizar feito
            // antes/junto com o show() é ignorado; reforça no próximo pulse e,
            // se ainda assim não maximizar, ocupa os limites visíveis do monitor.
            Platform.runLater(() -> stage.setMaximized(true));
            PauseTransition ensure = new PauseTransition(javafx.util.Duration.millis(700));
            ensure.setOnFinished(event -> {
                if (!ctx.settings().operatorMaximized) {
                    return;
                }
                Rectangle2D visible = screens.get(operatorIndex).getVisualBounds();
                boolean covers = stage.getX() <= visible.getMinX() + 2
                        && stage.getY() <= visible.getMinY() + 2
                        && stage.getWidth() >= visible.getWidth() - 4
                        && stage.getHeight() >= visible.getHeight() - 4;
                if (!covers) {
                    stage.setX(visible.getMinX());
                    stage.setY(visible.getMinY());
                    stage.setWidth(visible.getWidth());
                    stage.setHeight(visible.getHeight());
                }
            });
            ensure.play();
        }
    }

    private void closeSplash() {
        SplashScreen current = splash;
        splash = null;
        if (current != null) {
            current.close();
        }
    }

    private void failBoot(Throwable t) {
        t.printStackTrace();
        logError(t);
        closeSplash();
        try {
            javafx.scene.control.Alert alert = new javafx.scene.control.Alert(
                    javafx.scene.control.Alert.AlertType.ERROR, "Não foi possível iniciar o Palco Studio:\n"
                    + (t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage()));
            alert.setHeaderText("Falha ao iniciar");
            alert.setTitle("Palco Studio");
            alert.showAndWait();
        } catch (Exception ignored) {
        }
        Platform.exit();
    }

    private void loadFonts() {
        String[] fonts = {"Inter-Regular.otf", "Inter-Medium.otf", "Inter-SemiBold.otf", "Inter-Bold.otf"};
        for (String font : fonts) {
            try (InputStream in = getClass().getResourceAsStream("/br/com/palco/ui/fonts/" + font)) {
                if (in != null) {
                    javafx.scene.text.Font.loadFont(in, 12);
                }
            } catch (Exception ignored) {
                // usa a fonte padrão do sistema como alternativa
            }
        }
    }

    private void logError(Throwable error) {
        try {
            Path log = (ctx != null ? ctx.paths.logsDir() : Path.of(System.getProperty("java.io.tmpdir")))
                    .resolve("palco-errors.log");
            if (log.getParent() != null) {
                Files.createDirectories(log.getParent());
            }
            StringBuilder sb = new StringBuilder();
            sb.append(LocalDateTime.now()).append(" [").append(Thread.currentThread().getName()).append("] ")
                    .append(error).append(System.lineSeparator());
            for (StackTraceElement element : error.getStackTrace()) {
                sb.append("    at ").append(element).append(System.lineSeparator());
            }
            sb.append(System.lineSeparator());
            Files.writeString(log, sb.toString(), StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Exception ignored) {
            // não há o que fazer se o log falhar
        }
        error.printStackTrace();
    }

    @Override
    public void stop() {
        try {
            if (window != null) {
                window.showWindow().hide();
            }
            if (ctx != null) {
                ctx.close();
            }
        } catch (Exception ignored) {
            // encerramento best-effort
        }
        System.exit(0);
    }
}
