package br.com.palco;

import br.com.palco.core.AppSettings;
import br.com.palco.core.UiWatchdog;
import br.com.palco.ui.MainWindow;
import javafx.animation.PauseTransition;
import javafx.application.Application;
import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.geometry.Rectangle2D;
import javafx.scene.Scene;
import javafx.scene.control.Label;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.scene.paint.Color;
import javafx.scene.text.Font;
import javafx.stage.Screen;
import javafx.stage.Stage;
import javafx.stage.StageStyle;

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
    private AppContext ctx;
    private MainWindow window;
    private Stage splashStage;
    private Label splashStatus;
    private long bootStartNanos;

    @Override
    public void start(Stage stage) {
        bootStartNanos = System.nanoTime();
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> logError(error));
        try {
            loadFonts();
            showSplash();
        } catch (Throwable t) {
            t.printStackTrace();
        }
        // A criação dos serviços (leitura de configurações, índices e player)
        // acontece fora da thread JavaFX para o splash continuar visível e
        // animado enquanto o app carrega.
        Thread.ofVirtual().name("palco-boot").start(() -> {
            try {
                AppContext created = AppContext.create();
                Platform.runLater(() -> {
                    ctx = created;
                    splashStatus("Preparando a interface...");
                    try {
                        buildMain(stage);
                    } catch (Throwable t) {
                        failBoot(t);
                    }
                });
            } catch (Throwable t) {
                Platform.runLater(() -> failBoot(t));
            }
        });
    }

    private void buildMain(Stage stage) {
        splashStatus("Carregando o player de vídeo...");
        window = new MainWindow(ctx, stage);
        Scene scene = new Scene(window.getRoot(), 1440, 900);
        var css = getClass().getResource("/br/com/palco/ui/app.css");
        if (css != null) {
            scene.getStylesheets().add(css.toExternalForm());
        }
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

        stage.show();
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

        if (settings.operatorMaximized) {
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

    // ------------------------------------------------------------ splash screen

    /**
     * Tela de abertura: janela sem moldura, no tema escuro do app, com o ícone,
     * o nome, uma barra de progresso animada e a etapa atual do carregamento.
     */
    private void showSplash() {
        ImageView logo = new ImageView();
        try (InputStream in = getClass().getResourceAsStream("/br/com/palco/ui/icon.png")) {
            if (in != null) {
                Image image = new Image(in, 108, 108, true, true);
                logo.setImage(image);
            }
        } catch (Exception ignored) {
            // logo é opcional
        }

        Label title = new Label("Palco Studio");
        title.setStyle("-fx-font-family: 'Inter'; -fx-font-size: 30px; -fx-font-weight: 800; -fx-text-fill: #F4F6FB;");
        Label subtitle = new Label("Vídeos para o telão da igreja");
        subtitle.setStyle("-fx-font-family: 'Inter'; -fx-font-size: 13px; -fx-text-fill: #8E99B0;");

        // Barra de progresso indeterminada própria (trilho escuro + brilho laranja
        // que vai e volta), no mesmo tom dos botões do app.
        Region track = new Region();
        track.setPrefSize(300, 6);
        track.setMinSize(300, 6);
        track.setMaxSize(300, 6);
        track.setStyle("-fx-background-color: #1B2233; -fx-background-radius: 6;");
        Region sweep = new Region();
        sweep.setPrefSize(110, 6);
        sweep.setMinSize(110, 6);
        sweep.setMaxSize(110, 6);
        sweep.setStyle("-fx-background-color: linear-gradient(to right, #FF5A4F, #FF9A6A); -fx-background-radius: 6;");
        sweep.setTranslateX(-110);
        StackPane bar = new StackPane(track, sweep);
        bar.setAlignment(Pos.CENTER_LEFT);
        bar.setMinSize(300, 6);
        bar.setMaxSize(300, 6);
        bar.setClip(new javafx.scene.shape.Rectangle(300, 6) {{
            setArcWidth(12);
            setArcHeight(12);
        }});
        javafx.animation.TranslateTransition slide = new javafx.animation.TranslateTransition(
                javafx.util.Duration.millis(1100), sweep);
        slide.setFromX(-110);
        slide.setToX(300);
        slide.setInterpolator(javafx.animation.Interpolator.EASE_BOTH);
        slide.setCycleCount(javafx.animation.Animation.INDEFINITE);
        slide.setAutoReverse(true);
        slide.play();

        splashStatus = new Label("Carregando...");
        splashStatus.setStyle("-fx-font-family: 'Inter'; -fx-font-size: 12px; -fx-text-fill: #A9B3C6;");

        VBox card = new VBox(12, logo, title, subtitle, bar, splashStatus);
        card.setAlignment(Pos.CENTER);
        card.setPadding(new Insets(34, 48, 30, 48));
        card.setMaxSize(460, 320);
        card.setStyle("-fx-background-color: #111521; -fx-background-radius: 20;"
                + " -fx-border-color: #1F2738; -fx-border-radius: 20; -fx-border-width: 1;");

        StackPane pane = new StackPane(card);
        pane.setStyle("-fx-background-color: #080A0F;");
        pane.setPadding(new Insets(10));

        Stage splash = new Stage(StageStyle.UNDECORATED);
        splash.initOwner(null);
        splash.setTitle("Palco Studio · carregando");
        splash.setResizable(false);
        splash.setAlwaysOnTop(true);
        Scene scene = new Scene(pane, 480, 340);
        scene.setFill(Color.web("#080A0F"));
        splash.setScene(scene);
        Rectangle2D screen = Screen.getPrimary().getBounds();
        splash.setX(screen.getMinX() + (screen.getWidth() - 480) / 2.0);
        splash.setY(screen.getMinY() + (screen.getHeight() - 340) / 2.0);
        splashStage = splash;
        splash.show();
    }

    private void splashStatus(String message) {
        if (splashStatus != null) {
            splashStatus.setText(message);
        }
    }

    private void closeSplash() {
        if (splashStage != null) {
            try {
                splashStage.hide();
            } catch (Exception ignored) {
            }
            splashStage = null;
            splashStatus = null;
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
                    Font.loadFont(in, 12);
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
