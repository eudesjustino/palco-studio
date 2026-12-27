package br.com.palco.media;

import javafx.animation.PauseTransition;
import javafx.application.Platform;
import javafx.geometry.Rectangle2D;
import javafx.scene.Cursor;
import javafx.scene.Scene;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyCombination;
import javafx.scene.input.KeyEvent;
import javafx.scene.control.Label;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.scene.paint.Color;
import javafx.scene.shape.Rectangle;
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
    /**
     * Imagem de espera (Administração): fica atrás do vídeo e só aparece
     * enquanto o vídeo ainda não tem quadro. Sem imagem, a tela é preta.
     */
    private final ImageView idleView = new ImageView();
    private Image idleImage;
    /** Camada preta por cima do vídeo: é ela que escurece a imagem no fade-out do fim. */
    private final Rectangle fadeOverlay = new Rectangle();
    /**
     * Aviso de falha (Fase D): quando o vídeo não toca, o telão continua na
     * tela mostrando o que aconteceu — em vez de sumir (preto) sem explicação.
     */
    private final VBox failureBox = new VBox(14);
    private final Label failureHeading = new Label();
    private final Label failureTitle = new Label();
    private final Label failureMessage = new Label();
    private final Label failureHint = new Label();
    private final Scene scene;
    private boolean cursorHidden = true;
    private boolean alwaysOnTopRequested = true;
    /**
     * Operador e show no mesmo monitor: o telão não fica "sempre no topo" para
     * o operador não perder o acesso à janela do programa.
     */
    private boolean sameScreenAsOperator;
    /** O telão está sendo encerrado pelo operador (não é o ESC que o tirou da tela cheia). */
    private boolean closing;
    /**
     * Ação do ESC na tela do show (o PlaybackService liga em "Encerrar show").
     * Sem ação ligada, o ESC continua só sendo consumido.
     */
    private volatile Runnable onEscape;

    public ShowWindow() {
        this.imageView = new ImageView();
        this.imageView.setPreserveRatio(true);
        this.imageView.setSmooth(true);
        this.idleView.setPreserveRatio(true);
        this.idleView.setSmooth(true);
        this.idleView.setMouseTransparent(true);
        this.idleView.setVisible(false);
        fadeOverlay.setFill(Color.BLACK);
        fadeOverlay.setOpacity(0);
        fadeOverlay.setMouseTransparent(true);
        fadeOverlay.setManaged(false);
        failureHeading.setStyle("-fx-font-size: 34px; -fx-font-weight: bold; -fx-text-fill: #FFFFFF;");
        failureTitle.setStyle("-fx-font-size: 22px; -fx-font-weight: bold; -fx-text-fill: #FFB4A8;");
        failureMessage.setStyle("-fx-font-size: 19px; -fx-text-fill: #D6DCE4;");
        failureHint.setStyle("-fx-font-size: 15px; -fx-text-fill: #8B949E;");
        for (Label l : List.of(failureHeading, failureTitle, failureMessage, failureHint)) {
            l.setWrapText(true);
            l.setMaxWidth(1000);
            l.setAlignment(javafx.geometry.Pos.CENTER);
            l.setTextAlignment(javafx.scene.text.TextAlignment.CENTER);
        }
        failureBox.getChildren().addAll(failureHeading, failureTitle, failureMessage, failureHint);
        failureBox.setAlignment(javafx.geometry.Pos.CENTER);
        failureBox.setStyle("-fx-background-color: #0B0D10; -fx-padding: 48px;");
        // Continua gerenciada pelo StackPane (que a estica por cima de tudo);
        // escondida por visible=false, não aparece nem ocupa nada.
        failureBox.setVisible(false);
        failureBox.setMouseTransparent(true);
        StackPane root = new StackPane(idleView, imageView, fadeOverlay, failureBox);
        root.setStyle("-fx-background-color: #000000;");
        this.scene = new Scene(root, 1280, 720, Color.BLACK);
        this.imageView.fitWidthProperty().bind(scene.widthProperty());
        this.imageView.fitHeightProperty().bind(scene.heightProperty());
        this.idleView.fitWidthProperty().bind(scene.widthProperty());
        this.idleView.fitHeightProperty().bind(scene.heightProperty());
        // A imagem de espera sai sozinha quando o primeiro quadro do vídeo chega
        // e volta quando a tela é limpa para o próximo vídeo carregar.
        this.imageView.imageProperty().addListener((obs, old, image) ->
                idleView.setVisible(image == null && idleImage != null));
        fadeOverlay.widthProperty().bind(scene.widthProperty());
        fadeOverlay.heightProperty().bind(scene.heightProperty());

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
        // O telão não tem teclado: ESC não encerra o show nem sai da tela cheia.
        // As teclas são consumidas aqui para não chegarem ao tratamento de tela
        // cheia do sistema; se por algum outro motivo o Windows tirar a tela
        // cheia, ela é reafirmada na hora. Com o show no ar, o ESC encerra o
        // show (a mesma ação do botão "Encerrar show").
        this.scene.addEventFilter(KeyEvent.KEY_PRESSED, event -> {
            if (event.getCode() == KeyCode.ESCAPE) {
                event.consume();
                Runnable action = onEscape;
                if (action != null) {
                    action.run();
                }
            }
        });
        this.scene.addEventFilter(KeyEvent.KEY_RELEASED, event -> {
            if (event.getCode() == KeyCode.ESCAPE) {
                event.consume();
            }
        });
        this.stage.fullScreenProperty().addListener((obs, was, fullScreen) -> {
            if (!fullScreen && !closing && stage.isShowing()) {
                Platform.runLater(() -> {
                    if (!closing && stage.isShowing() && !stage.isFullScreen()) {
                        stage.setFullScreen(true);
                    }
                });
            }
        });
    }

    public ImageView imageView() {
        return imageView;
    }

    /**
     * Mostra no telão o aviso de que o vídeo não tocou (Fase D): título curto,
     * nome do vídeo, o motivo em linguagem clara e o que fazer. Fica na tela até
     * outro vídeo começar ({@link #clearFailure()}) ou o operador fechar (ESC).
     */
    public void showFailure(String heading, String videoTitle, String message, String hint) {
        failureHeading.setText(heading == null ? "" : heading);
        String cleanTitle = videoTitle == null ? "" : videoTitle.trim();
        // Quando a própria mensagem já cita o vídeo, a linha do título sai
        // para o cartão não repetir o mesmo nome duas vezes.
        boolean showTitle = !cleanTitle.isEmpty() && (message == null || !message.contains(cleanTitle));
        failureTitle.setText(cleanTitle);
        failureTitle.setVisible(showTitle);
        failureTitle.setManaged(showTitle);
        failureMessage.setText(message == null ? "" : message);
        failureHint.setText(hint == null ? "" : hint);
        failureBox.setVisible(true);
        // O cartão pede o foco: o ESC (e o aviso "pressione ESC") vale já, mesmo
        // que o operador tenha clicado na janela dele depois de mandar tocar.
        if (stage.isShowing()) {
            stage.toFront();
            stage.requestFocus();
        }
    }

    /** Tira o aviso de falha do telão (o próximo vídeo começa limpo). */
    public void clearFailure() {
        if (failureBox.isVisible()) {
            failureBox.setVisible(false);
            failureHeading.setText("");
            failureTitle.setText("");
            failureMessage.setText("");
            failureHint.setText("");
        }
    }

    /** O aviso de falha está na tela? (diagnóstico e testes) */
    public boolean failureShowing() {
        return failureBox.isVisible();
    }

    /**
     * Define a imagem de espera da tela do show ({@code null} = tela preta,
     * padrão). Ela aparece enquanto o vídeo não tem quadro.
     */
    public void setIdleImage(Image image) {
        this.idleImage = image;
        this.idleView.setImage(image);
        this.idleView.setVisible(image != null && imageView.getImage() == null);
    }

    /** Liga o ESC da tela do show à ação de encerrar o show (null desliga). */
    public void setOnEscape(Runnable action) {
        this.onEscape = action;
    }

    /**
     * Opacidade da camada preta sobre o vídeo (0 = imagem normal, 1 = preta).
     * O PlaybackService liga esta propriedade ao fade-out do fim do vídeo.
     */
    public javafx.beans.property.DoubleProperty fadeOpacityProperty() {
        return fadeOverlay.opacityProperty();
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
        showOn(screenIndex, alwaysOnTop, hideCursor, sameScreenAsOperator, true);
    }

    /**
     * @param bringToFront trazer o telão para a frente agora. No mesmo monitor o
     *                     operador alterna com Alt+Tab: reafirmar o tamanho no
     *                     meio da reprodução não pode roubar a frente da janela
     *                     do operador (por isso a reabertura do vídeo usa false).
     */
    public void showOn(int screenIndex, boolean alwaysOnTop, boolean hideCursor, boolean sameScreenAsOperator,
                       boolean bringToFront) {
        clearFailure(); // o telão reabre limpo; um aviso de falha antigo não fica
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
            bringToFront = true;
        }
        if (!stage.isFullScreen()) {
            stage.setFullScreen(true);
        }
        applyAlwaysOnTop();
        if (bringToFront) {
            stage.toFront();
        }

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
        clearFailure();
        if (stage.isShowing()) {
            closing = true;
            try {
                stage.setFullScreen(false);
                stage.hide();
            } finally {
                closing = false;
            }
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
        boolean top = shouldStayOnTop();
        if (stage.isAlwaysOnTop() != top) {
            // Só mexe quando precisa: no Windows, chamar setAlwaysOnTop(false) em
            // quem já não está no topo traz a janela para a frente — no mesmo
            // monitor isso jogava o telão por cima da janela do operador.
            stage.setAlwaysOnTop(top);
        }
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
            closing = true;
            stage.setFullScreen(false);
            stage.close();
        } catch (RuntimeException ignored) {
        } finally {
            closing = false;
        }
    }
}
