package br.com.palco.media;

import javafx.geometry.Rectangle2D;
import javafx.scene.Cursor;
import javafx.scene.Scene;
import javafx.scene.image.ImageView;
import javafx.scene.input.KeyCombination;
import javafx.scene.layout.StackPane;
import javafx.scene.paint.Color;
import javafx.stage.Screen;
import javafx.stage.Stage;
import javafx.stage.StageStyle;

import java.util.List;

/**
 * Janela de exibição do show: fullscreen, sem botões, sem barras e sem cursor.
 * Toda operação é feita pela tela do operador.
 */
public final class ShowWindow {
    private final Stage stage;
    private final ImageView imageView;
    private final Scene scene;
    private boolean cursorHidden = true;
    private boolean alwaysOnTopRequested = true;

    public ShowWindow() {
        this.imageView = new ImageView();
        this.imageView.setPreserveRatio(true);
        this.imageView.setSmooth(true);
        StackPane root = new StackPane(imageView);
        root.setStyle("-fx-background-color: #000000;");
        this.scene = new Scene(root, 1280, 720, Color.BLACK);
        this.imageView.fitWidthProperty().bind(scene.widthProperty());
        this.imageView.fitHeightProperty().bind(scene.heightProperty());

        this.stage = new Stage(StageStyle.UNDECORATED);
        this.stage.setScene(scene);
        this.stage.setTitle("Palco Studio · Tela do Show");
        this.stage.setFullScreenExitKeyCombination(KeyCombination.NO_MATCH);
        this.stage.setFullScreenExitHint("");
        this.stage.setResizable(false);
        this.stage.setOnCloseRequest(event -> event.consume());
    }

    public ImageView imageView() {
        return imageView;
    }

    public boolean isShowing() {
        return stage.isShowing();
    }

    /**
     * Abre (ou reposiciona) a tela do show no monitor configurado, em fullscreen.
     * O índice é ajustado ao número de monitores disponíveis.
     */
    public void showOn(int screenIndex, boolean alwaysOnTop, boolean hideCursor) {
        List<Screen> screens = Screen.getScreens();
        if (screens.isEmpty()) {
            return;
        }
        int index = Math.floorMod(screenIndex, screens.size());
        Screen screen = screens.get(index);
        Rectangle2D bounds = screen.getBounds();

        this.cursorHidden = hideCursor;
        scene.setCursor(hideCursor ? Cursor.NONE : Cursor.DEFAULT);
        this.alwaysOnTopRequested = alwaysOnTop;
        applyAlwaysOnTop();
        stage.setFullScreenExitKeyCombination(KeyCombination.NO_MATCH);

        // Posiciona a janela no monitor escolhido antes de entrar em fullscreen.
        stage.setX(bounds.getMinX());
        stage.setY(bounds.getMinY());
        stage.setWidth(bounds.getWidth());
        stage.setHeight(bounds.getHeight());

        if (!stage.isShowing()) {
            stage.show();
        }
        if (!stage.isFullScreen()) {
            stage.setFullScreen(true);
        }
        stage.toFront();
    }

    public void hide() {
        if (stage.isShowing()) {
            stage.setFullScreen(false);
            stage.hide();
        }
    }

    public void setAlwaysOnTop(boolean alwaysOnTop) {
        this.alwaysOnTopRequested = alwaysOnTop;
        applyAlwaysOnTop();
    }

    /**
     * Em um único monitor o show nunca fica "sempre no topo": assim o operador
     * continua acessível para pausar, avançar ou fechar a exibição.
     */
    private void applyAlwaysOnTop() {
        boolean multipleScreens = Screen.getScreens().size() > 1;
        stage.setAlwaysOnTop(alwaysOnTopRequested && multipleScreens);
    }

    public void setHideCursor(boolean hideCursor) {
        this.cursorHidden = hideCursor;
        scene.setCursor(hideCursor ? Cursor.NONE : Cursor.DEFAULT);
    }

    public void close() {
        try {
            stage.setFullScreen(false);
            stage.close();
        } catch (RuntimeException ignored) {
        }
    }
}
