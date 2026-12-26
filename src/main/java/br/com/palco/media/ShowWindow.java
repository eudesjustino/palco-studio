package br.com.palco.media;

import javafx.animation.PauseTransition;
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
import javafx.util.Duration;

import java.util.List;

/**
 * Janela de exibição do show: tela cheia de verdade (cobre inclusive a barra de
 * tarefas do Windows), sem botões, sem barras e sem cursor. Toda operação é
 * feita pela tela do operador.
 */
public final class ShowWindow {
    private final Stage stage;
    private final ImageView imageView;
    private final Scene scene;
    private boolean cursorHidden = true;
    private boolean alwaysOnTopRequested = true;
    /**
     * Operador e show no mesmo monitor: o telão não fica "sempre no topo" para
     * o operador não perder o acesso à janela do programa.
     */
    private boolean sameScreenAsOperator;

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
        // Sem setResizable(false): no Windows uma janela "não redimensionável"
        // não ocupa a tela inteira em fullscreen e deixa a barra de tarefas à
        // mostra. O tamanho é sempre o do monitor inteiro.
        this.stage.setOnCloseRequest(event -> event.consume());
        // Se outro programa (ou a barra de tarefas) passar na frente, o telão
        // volta a ficar no topo sem roubar o foco de quem está operando.
        this.stage.focusedProperty().addListener((obs, was, focused) -> {
            if (!focused && stage.isShowing()) {
                raiseAboveTaskbar();
            }
        });
    }

    public ImageView imageView() {
        return imageView;
    }

    public boolean isShowing() {
        return stage.isShowing();
    }

    /**
     * Abre (ou reposiciona) a tela do show no monitor configurado, em tela
     * cheia sobre a barra de tarefas. O índice é ajustado ao número de
     * monitores disponíveis.
     *
     * @param alwaysOnTop           manter o telão acima de outras janelas e da barra de tarefas
     * @param sameScreenAsOperator  operador e show estão no mesmo monitor
     */
    public void showOn(int screenIndex, boolean alwaysOnTop, boolean hideCursor, boolean sameScreenAsOperator) {
        List<Screen> screens = Screen.getScreens();
        if (screens.isEmpty()) {
            return;
        }
        int index = Math.floorMod(screenIndex, screens.size());
        Screen screen = screens.get(index);
        Rectangle2D bounds = screen.getBounds();

        this.cursorHidden = hideCursor;
        this.sameScreenAsOperator = sameScreenAsOperator;
        scene.setCursor(hideCursor ? Cursor.NONE : Cursor.DEFAULT);
        this.alwaysOnTopRequested = alwaysOnTop;
        stage.setFullScreenExitKeyCombination(KeyCombination.NO_MATCH);

        // Posiciona a janela no monitor escolhido (retângulo inteiro, incluindo
        // a faixa da barra de tarefas) antes de entrar em fullscreen.
        coverScreen(bounds);

        if (!stage.isShowing()) {
            stage.show();
        }
        if (!stage.isFullScreen()) {
            stage.setFullScreen(true);
        }
        applyAlwaysOnTop();
        stage.toFront();

        // O Windows leva alguns instantes para criar/assentar a janela em tela
        // cheia; sem reforçar, ela pode ficar com a altura da área útil (barra
        // de tarefas visível) ou atrás dela.
        reinforce(bounds, 120);
        reinforce(bounds, 450);
        reinforce(bounds, 1000);
    }

    private void coverScreen(Rectangle2D bounds) {
        stage.setX(bounds.getMinX());
        stage.setY(bounds.getMinY());
        stage.setWidth(bounds.getWidth());
        stage.setHeight(bounds.getHeight());
    }

    private void reinforce(Rectangle2D bounds, int delayMs) {
        PauseTransition pause = new PauseTransition(Duration.millis(delayMs));
        pause.setOnFinished(event -> {
            if (!stage.isShowing()) {
                return;
            }
            if (!stage.isFullScreen()) {
                coverScreen(bounds);
                stage.setFullScreen(true);
            }
            applyAlwaysOnTop();
        });
        pause.play();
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

    public void setSameScreenAsOperator(boolean sameScreen) {
        this.sameScreenAsOperator = sameScreen;
        applyAlwaysOnTop();
    }

    private void applyAlwaysOnTop() {
        stage.setAlwaysOnTop(shouldStayOnTop());
    }

    private boolean shouldStayOnTop() {
        // Em monitores separados o telão fica sempre acima de tudo (inclusive
        // da barra de tarefas). No mesmo monitor, não: o operador precisa
        // conseguir trazer a janela do programa de volta.
        return alwaysOnTopRequested && !sameScreenAsOperator;
    }

    /** Reafirma o telão acima da barra de tarefas sem ativar a janela. */
    private void raiseAboveTaskbar() {
        if (!shouldStayOnTop()) {
            return;
        }
        // Alternar o estado força o Windows a reordenar a janela no topo.
        stage.setAlwaysOnTop(false);
        stage.setAlwaysOnTop(true);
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
