package br.com.palco.ui;

import javafx.animation.Interpolator;
import javafx.animation.KeyFrame;
import javafx.animation.KeyValue;
import javafx.animation.Timeline;
import javafx.application.Platform;
import javafx.beans.property.DoubleProperty;
import javafx.beans.property.SimpleDoubleProperty;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.geometry.Rectangle2D;
import javafx.scene.Scene;
import javafx.scene.control.Label;
import javafx.scene.control.OverrunStyle;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.scene.paint.Color;
import javafx.scene.shape.Rectangle;
import javafx.stage.Screen;
import javafx.stage.Stage;
import javafx.stage.StageStyle;
import javafx.util.Duration;

import java.io.InputStream;

/**
 * Tela de abertura: janela sem moldura, no tema escuro do app, com o ícone, o
 * nome, uma barra de progresso determinada (0–100%), a porcentagem e a etapa
 * que está sendo carregada (ex.: "Carregando o player de vídeo (VLC)…").
 */
public final class SplashScreen {
    private static final double WIDTH = 480;
    private static final double HEIGHT = 340;

    private final Stage stage = new Stage(StageStyle.UNDECORATED);
    private final BootProgressBar model = new BootProgressBar();
    private final DoubleProperty fillWidth = new SimpleDoubleProperty(0);
    private final Label percent = new Label("0%");
    private final Label status = new Label("Iniciando o Palco Studio…");
    private Timeline animation;
    private boolean closed;

    public SplashScreen() {
        build();
    }

    /** Mostra a janela de abertura no centro do monitor principal. */
    public void show() {
        Rectangle2D screen = Screen.getPrimary().getBounds();
        stage.setX(screen.getMinX() + (screen.getWidth() - WIDTH) / 2.0);
        stage.setY(screen.getMinY() + (screen.getHeight() - HEIGHT) / 2.0);
        stage.show();
    }

    /**
     * Atualiza a barra e a etapa atual. Pode ser chamada de qualquer thread:
     * fora da thread do JavaFX o desenho é agendado nela.
     */
    public void progress(double fraction, String message) {
        if (Platform.isFxApplicationThread()) {
            apply(fraction, message);
        } else {
            Platform.runLater(() -> apply(fraction, message));
        }
    }

    private void apply(double fraction, String message) {
        if (closed) {
            return;
        }
        model.setFraction(fraction);
        if (message != null && !message.isBlank()) {
            status.setText(message);
        }
        percent.setText(model.percentText());
        double target = model.fillWidth();
        if (animation != null) {
            animation.stop();
        }
        // O preenchimento anda até o novo ponto em 0,2 s: curto para não
        // parecer parado quando a etapa seguinte começa logo em seguida.
        animation = new Timeline(new KeyFrame(Duration.millis(200),
                new KeyValue(fillWidth, target, Interpolator.EASE_OUT)));
        animation.play();
    }

    /** Fecha a janela de abertura; atualizações seguintes são ignoradas. */
    public void close() {
        closed = true;
        if (animation != null) {
            animation.stop();
            animation = null;
        }
        try {
            stage.hide();
        } catch (Exception ignored) {
            // fechar o splash é best-effort
        }
    }

    private void build() {
        ImageView logo = new ImageView();
        try (InputStream in = getClass().getResourceAsStream("/br/com/palco/ui/icon.png")) {
            if (in != null) {
                logo.setImage(new Image(in, 108, 108, true, true));
            }
        } catch (Exception ignored) {
            // logo é opcional
        }

        Label title = new Label("Palco Studio");
        title.setStyle("-fx-font-family: 'Inter'; -fx-font-size: 30px; -fx-font-weight: 800; -fx-text-fill: #F4F6FB;");
        Label subtitle = new Label("Vídeos do YouTube para igreja");
        subtitle.setStyle("-fx-font-family: 'Inter'; -fx-font-size: 13px; -fx-text-fill: #8E99B0;");

        // Trilho escuro + preenchimento laranja proporcional ao progresso.
        Region track = new Region();
        track.setPrefSize(BootProgressBar.WIDTH, 6);
        track.setMinSize(BootProgressBar.WIDTH, 6);
        track.setMaxSize(BootProgressBar.WIDTH, 6);
        track.setStyle("-fx-background-color: #1B2233; -fx-background-radius: 6;");
        Region fill = new Region();
        fill.setMinWidth(0);
        fill.prefWidthProperty().bind(fillWidth);
        fill.maxWidthProperty().bind(fillWidth);
        fill.setPrefHeight(6);
        fill.setMinHeight(6);
        fill.setMaxHeight(6);
        fill.setStyle("-fx-background-color: linear-gradient(to right, #FF5A4F, #FF9A6A); -fx-background-radius: 6;");
        StackPane bar = new StackPane(track, fill);
        bar.setAlignment(Pos.CENTER_LEFT);
        bar.setMinSize(BootProgressBar.WIDTH, 6);
        bar.setMaxSize(BootProgressBar.WIDTH, 6);
        Rectangle clip = new Rectangle(BootProgressBar.WIDTH, 6);
        clip.setArcWidth(12);
        clip.setArcHeight(12);
        bar.setClip(clip);

        // Etapa atual à esquerda e porcentagem à direita, na mesma largura da barra.
        status.setStyle("-fx-font-family: 'Inter'; -fx-font-size: 12px; -fx-text-fill: #A9B3C6;");
        status.setTextOverrun(OverrunStyle.ELLIPSIS);
        percent.setStyle("-fx-font-family: 'Inter'; -fx-font-size: 12px; -fx-font-weight: 700; -fx-text-fill: #FF9A6A;");
        percent.setMinWidth(Region.USE_PREF_SIZE);
        HBox info = new HBox(10, status, percent);
        info.setAlignment(Pos.CENTER_LEFT);
        info.setMinWidth(BootProgressBar.WIDTH);
        info.setMaxWidth(BootProgressBar.WIDTH);
        HBox.setHgrow(status, Priority.ALWAYS);

        VBox card = new VBox(10, logo, title, subtitle, bar, info);
        card.setAlignment(Pos.CENTER);
        card.setPadding(new Insets(30, 48, 26, 48));
        card.setMaxSize(460, 320);
        card.setStyle("-fx-background-color: #111521; -fx-background-radius: 20;"
                + " -fx-border-color: #1F2738; -fx-border-radius: 20; -fx-border-width: 1;");

        StackPane pane = new StackPane(card);
        pane.setStyle("-fx-background-color: #080A0F;");
        pane.setPadding(new Insets(10));

        stage.setTitle("Palco Studio · carregando");
        stage.setResizable(false);
        stage.setAlwaysOnTop(true);
        Scene scene = new Scene(pane, WIDTH, HEIGHT);
        scene.setFill(Color.web("#080A0F"));
        stage.setScene(scene);
    }
}
