package br.com.palco.ui;

import br.com.palco.AppContext;
import br.com.palco.domain.Video;
import br.com.palco.util.Formatters;
import javafx.application.Platform;
import javafx.beans.binding.Bindings;
import javafx.beans.property.BooleanProperty;
import javafx.beans.property.LongProperty;
import javafx.beans.property.SimpleBooleanProperty;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ProgressIndicator;
import javafx.scene.control.Slider;
import javafx.scene.image.ImageView;
import javafx.scene.paint.Color;
import javafx.scene.shape.Rectangle;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;

import java.util.function.Consumer;

/**
 * Prévia do operador em modal suspenso: aberta pelos botões "Prévia" da busca
 * e da fila, mostra o vídeo somente na tela do operador, com play/pause,
 * parar, volume e barra de progresso arrastável para ir a qualquer ponto.
 */
public final class PreviewModal extends VBox {
    private final AppContext ctx;
    private final MainWindow host;

    private final ImageView previewImage = new ImageView();
    private final Label previewTitle = new Label();
    private final Label previewMeta = new Label();
    private final Label previewState = new Label();
    private final Label previewTime = new Label("0:00");
    private final Label previewLength = new Label("0:00");
    private final SeekBar previewSeek = new SeekBar();
    private final Slider previewVolume = new Slider(0, 100, 60);
    private Button previewPlayButton;
    private Button sendToShowButton;
    /** Último vídeo que passou pela prévia: depois de "Parar", o play toca ele de novo. */
    private Video lastVideo;
    private final BooleanProperty canRestart = new SimpleBooleanProperty(false);

    public PreviewModal(AppContext ctx, MainWindow host) {
        this.ctx = ctx;
        this.host = host;
        Video initial = ctx.playback.previewVideoProperty().get();
        if (initial != null) {
            lastVideo = initial;
            canRestart.set(true);
        }
        ctx.playback.previewVideoProperty().addListener((obs, old, value) -> {
            if (value != null) {
                lastVideo = value;
                canRestart.set(true);
            }
        });
        getStyleClass().add("dialog-root");
        setSpacing(12);
        setPrefWidth(800);
        setMaxWidth(800);
        setMaxHeight(javafx.scene.layout.Region.USE_PREF_SIZE);

        // Cabeçalho
        StackPane iconBox = new StackPane(Icons.icon("play", 18, "#FF8B7E"));
        iconBox.getStyleClass().add("feature-icon");
        iconBox.setMinSize(38, 38);
        iconBox.setPrefSize(38, 38);
        iconBox.setMaxSize(38, 38);
        Label title = new Label("Prévia do operador");
        title.getStyleClass().add("dialog-title");
        Label subtitle = new Label("Confira o vídeo só na sua tela antes de enviá-lo ao telão. A tela do show não é afetada.");
        subtitle.getStyleClass().add("dialog-subtitle");
        subtitle.setWrapText(true);
        VBox heading = new VBox(3, title, subtitle);
        HBox.setHgrow(heading, Priority.ALWAYS);
        Button close = Ui.iconButton("close", "Fechar prévia (Esc)", "btn", "btn-ghost", "btn-icon", "btn-tiny");
        close.setOnAction(event -> host.hideModal());
        HBox header = new HBox(10, iconBox, heading, close);
        header.setAlignment(Pos.TOP_LEFT);

        // Superfície de vídeo (o VLC desenha aqui)
        StackPane surface = new StackPane();
        surface.getStyleClass().add("video-surface");
        surface.setMinHeight(400);
        surface.setPrefHeight(400);
        surface.setMaxHeight(400);
        previewImage.setPreserveRatio(true);
        previewImage.setSmooth(true);
        previewImage.setManaged(false);
        previewImage.fitWidthProperty().bind(surface.widthProperty());
        previewImage.fitHeightProperty().bind(surface.heightProperty());

        ProgressIndicator spinner = new ProgressIndicator();
        spinner.setPrefSize(36, 36);
        spinner.setMaxSize(36, 36);
        spinner.getStyleClass().add("accent-spinner");
        Label loadingLabel = new Label("Preparando vídeo...");
        loadingLabel.getStyleClass().add("overlay-title");
        loadingLabel.textProperty().bind(ctx.playback.previewStatusProperty());
        VBox loadingOverlay = new VBox(9, spinner, loadingLabel);
        loadingOverlay.setAlignment(Pos.CENTER);
        loadingOverlay.getStyleClass().add("video-overlay");
        loadingOverlay.visibleProperty().bind(ctx.playback.previewLoadingProperty());
        loadingOverlay.managedProperty().bind(ctx.playback.previewLoadingProperty());

        StackPane emptyIcon = new StackPane(Icons.icon("play", 26, "#FF7A6E"));
        emptyIcon.getStyleClass().add("overlay-icon");
        emptyIcon.setMinSize(58, 58);
        emptyIcon.setPrefSize(58, 58);
        emptyIcon.setMaxSize(58, 58);
        Label emptyTitle = new Label("Nenhum vídeo na prévia");
        emptyTitle.getStyleClass().add("overlay-title");
        emptyTitle.textProperty().bind(Bindings.createStringBinding(
                () -> canRestart.get() ? "Prévia parada" : "Nenhum vídeo na prévia", canRestart));
        Label emptySubtitle = new Label("Escolha um vídeo na busca ou na fila e clique em Prévia.");
        emptySubtitle.getStyleClass().add("overlay-subtitle");
        emptySubtitle.textProperty().bind(Bindings.createStringBinding(
                () -> canRestart.get()
                        ? "Clique em tocar para ver o mesmo vídeo de novo, ou feche e escolha outro."
                        : "Escolha um vídeo na busca ou na fila e clique em Prévia.",
                canRestart));
        emptySubtitle.setWrapText(true);
        emptySubtitle.setMaxWidth(340);
        emptySubtitle.setTextAlignment(javafx.scene.text.TextAlignment.CENTER);
        VBox emptyOverlay = new VBox(8, emptyIcon, emptyTitle, emptySubtitle);
        emptyOverlay.setAlignment(Pos.CENTER);
        emptyOverlay.getStyleClass().add("video-overlay");
        emptyOverlay.visibleProperty().bind(Bindings.createBooleanBinding(
                () -> ctx.playback.previewVideoProperty().get() == null && !ctx.playback.previewLoadingProperty().get()
                        && ctx.playback.previewErrorProperty().get().isEmpty(),
                ctx.playback.previewVideoProperty(), ctx.playback.previewLoadingProperty(),
                ctx.playback.previewErrorProperty()));
        emptyOverlay.managedProperty().bind(emptyOverlay.visibleProperty());

        // Falha visível (Fase D): quando a prévia não toca, o motivo fica na
        // tela da prévia (em vez de só um aviso que some) até o operador
        // escolher outro vídeo ou fechar.
        Label errorTitle = new Label("Não foi possível tocar na prévia");
        errorTitle.getStyleClass().add("overlay-title");
        Label errorDetail = new Label();
        errorDetail.getStyleClass().add("overlay-subtitle");
        errorDetail.setWrapText(true);
        errorDetail.setMaxWidth(560);
        errorDetail.setTextAlignment(javafx.scene.text.TextAlignment.CENTER);
        errorDetail.textProperty().bind(ctx.playback.previewErrorProperty());
        VBox errorOverlay = new VBox(10, errorTitle, errorDetail);
        errorOverlay.setAlignment(Pos.CENTER);
        errorOverlay.getStyleClass().add("video-overlay");
        errorOverlay.visibleProperty().bind(ctx.playback.previewErrorProperty().isNotEmpty());
        errorOverlay.managedProperty().bind(errorOverlay.visibleProperty());

        // Fade-out do fim do vídeo: a imagem escurece junto com o som.
        Rectangle previewFade = new Rectangle();
        previewFade.setFill(Color.BLACK);
        previewFade.setMouseTransparent(true);
        // Fora do layout: a largura presa à do painel não pode realimentar o
        // cálculo de tamanho do modal (ele cresceria a cada layout).
        previewFade.setManaged(false);
        previewFade.widthProperty().bind(surface.widthProperty());
        previewFade.heightProperty().bind(surface.heightProperty());
        previewFade.opacityProperty().bind(ctx.playback.previewFadeProperty());

        surface.getChildren().addAll(previewImage, previewFade, emptyOverlay, loadingOverlay, errorOverlay);

        // Informações do vídeo
        previewTitle.getStyleClass().add("now-title");
        previewTitle.setWrapText(true);
        previewTitle.textProperty().bind(Bindings.createStringBinding(() -> {
            Video v = ctx.playback.previewVideoProperty().get();
            if (v == null) {
                v = lastVideo;
            }
            return v == null ? "Nenhum vídeo selecionado" : v.displayTitle();
        }, ctx.playback.previewVideoProperty(), ctx.playlist.items(), canRestart));
        previewMeta.getStyleClass().add("now-meta");
        previewMeta.setWrapText(true);
        previewMeta.textProperty().bind(Bindings.createStringBinding(() -> {
            Video v = ctx.playback.previewVideoProperty().get();
            if (v == null) {
                v = lastVideo;
            }
            if (v == null) {
                return "A prévia toca somente na tela do operador";
            }
            String channel = v.channel == null || v.channel.isBlank() ? "YouTube" : v.channel;
            String duration = v.durationLabel();
            String base = channel + (duration.isBlank() ? "" : " · " + duration);
            return v.hasCustomLabel() ? "Vídeo original: " + v.title + " · " + base : base;
        }, ctx.playback.previewVideoProperty(), ctx.playlist.items(), canRestart));

        previewState.getStyleClass().add("state-label");
        previewState.textProperty().bind(Bindings.createStringBinding(() -> {
            if (ctx.playback.previewLoadingProperty().get()) {
                return "Preparando...";
            }
            if (ctx.playback.previewPlayingProperty().get()) {
                return "Tocando";
            }
            return ctx.playback.previewVideoProperty().get() == null ? "Parado" : "Pausado";
        }, ctx.playback.previewLoadingProperty(), ctx.playback.previewPlayingProperty(), ctx.playback.previewVideoProperty()));

        VBox infoRow = new VBox(4, previewTitle, previewMeta);
        // Resolução em uso, formato, taxa da rede, buffer e qualidade (automática),
        // em tempo real — a mesma linha que a aba "Ao vivo" mostra para o show.
        Label previewTelemetry = new Label();
        previewTelemetry.getStyleClass().add("show-telemetry");
        previewTelemetry.setWrapText(true);
        previewTelemetry.textProperty().bind(ctx.playback.previewTelemetryProperty());
        previewTelemetry.visibleProperty().bind(ctx.playback.previewTelemetryProperty().isNotEmpty());
        previewTelemetry.managedProperty().bind(previewTelemetry.visibleProperty());
        infoRow.getChildren().add(previewTelemetry);

        // Barra de progresso arrastável
        HBox seekRow = buildSeekRow(previewTime, previewLength, previewSeek,
                ms -> ctx.playback.seekPreview(ms), ctx.playback.previewLengthProperty(), ctx.playback.previewTimeProperty());

        // Controles
        previewPlayButton = Ui.iconButton("play", "Tocar / pausar prévia", "btn", "btn-primary", "btn-round", "btn-play-lg");
        previewPlayButton.setOnAction(event -> {
            Video v = ctx.playback.previewVideoProperty().get();
            if (v != null) {
                ctx.playback.togglePreview();
            } else if (lastVideo != null) {
                // Depois de "Parar" a prévia fica vazia, mas o play volta a tocar
                // o mesmo vídeo (do início), em vez de não fazer nada.
                ctx.playback.playPreview(lastVideo);
            }
        });
        previewPlayButton.disableProperty().bind(Bindings.createBooleanBinding(
                () -> ctx.playback.previewLoadingProperty().get()
                        || (ctx.playback.previewVideoProperty().get() == null && lastVideo == null),
                ctx.playback.previewLoadingProperty(), ctx.playback.previewVideoProperty(), canRestart));
        ctx.playback.previewPlayingProperty().addListener((obs, old, value) -> updatePreviewPlayIcon());
        ctx.playback.previewLoadingProperty().addListener((obs, old, value) -> updatePreviewPlayIcon());

        Button previewStop = Ui.iconButton("stop", "Parar prévia", "btn", "btn-ghost", "btn-icon", "btn-round");
        previewStop.setOnAction(event -> ctx.playback.stopPreview());

        previewVolume.setPrefWidth(130);
        previewVolume.setMinWidth(80);
        previewVolume.getStyleClass().add("volume-slider");
        // O volume da prévia é o último escolhido pelo operador (fica salvo e
        // cada vídeo da prévia já começa com ele).
        previewVolume.setValue(ctx.playback.previewVolume());
        previewVolume.valueProperty().addListener((obs, old, value) -> ctx.playback.setPreviewVolume((int) Math.round(value.doubleValue())));
        Ui.tooltip(previewVolume, "Volume da prévia");

        sendToShowButton = Ui.button("Tocar no Show", "cast", "btn", "btn-soft", "btn-compact");
        sendToShowButton.setOnAction(event -> {
            Video v = ctx.playback.previewVideoProperty().get();
            if (v == null) {
                v = lastVideo; // prévia parada: o show começa do início
            }
            if (v != null) {
                // O telão continua do mesmo ponto que o operador está vendo na
                // prévia (fica sincronizado com a prévia), em vez de voltar ao início.
                ctx.playback.playOnShow(v, previewStartPosition());
                host.hideModal();
                // Leva o operador para a aba "Ao vivo" para acompanhar o telão.
                host.navigate("player");
            }
        });
        sendToShowButton.disableProperty().bind(Bindings.createBooleanBinding(
                () -> ctx.playback.previewVideoProperty().get() == null && lastVideo == null,
                ctx.playback.previewVideoProperty(), canRestart));
        Ui.tooltip(sendToShowButton, "Enviar o vídeo da prévia para a tela do show, continuando do ponto em que a prévia está");

        HBox controls = new HBox(10, previewPlayButton, previewStop, Ui.hspacer(),
                Icons.icon("volume", 17, Ui.MUTED), previewVolume, sendToShowButton);
        controls.setAlignment(Pos.CENTER_LEFT);

        getChildren().addAll(header, surface, infoRow, seekRow, controls);
        updatePreviewPlayIcon();
    }

    /** Superfície onde o VLC desenha a prévia. */
    public ImageView imageView() {
        return previewImage;
    }

    /**
     * Ponto em que o show deve começar quando o vídeo vai da prévia para o
     * telão: exatamente onde a prévia está. Se a prévia está no início ou já
     * perto do fim, o show começa do início.
     */
    private long previewStartPosition() {
        long time = ctx.playback.previewTimeProperty().get();
        long length = ctx.playback.previewLengthProperty().get();
        if (time < 2000) {
            return 0;
        }
        if (length > 0 && time > length - 5000) {
            return 0;
        }
        return time;
    }

    /** Chamado quando o modal é fechado (pelo X, Esc ou clique fora). */
    public void onClosed() {
        ctx.playback.stopPreview();
    }

    private HBox buildSeekRow(Label timeLabel, Label lengthLabel, SeekBar bar, Consumer<Long> seek,
                              LongProperty length, LongProperty time) {
        timeLabel.getStyleClass().add("time-label");
        lengthLabel.getStyleClass().add("time-label");
        timeLabel.setMinWidth(36);
        lengthLabel.setMinWidth(36);
        lengthLabel.setAlignment(Pos.CENTER_RIGHT);
        bar.lengthProperty().bind(length);
        bar.timeProperty().bind(time);
        bar.bufferedProperty().bind(ctx.playback.previewBufferedProperty());
        bar.setOnSeek(seek);
        timeLabel.textProperty().bind(Bindings.createStringBinding(
                () -> Formatters.time(bar.displayedTimeProperty().get()), bar.displayedTimeProperty()));
        lengthLabel.textProperty().bind(Bindings.createStringBinding(
                () -> Formatters.time(length.get()), length));

        HBox row = new HBox(10, timeLabel, bar, lengthLabel);
        row.setAlignment(Pos.CENTER_LEFT);
        HBox.setHgrow(bar, Priority.ALWAYS);
        return row;
    }

    private void updatePreviewPlayIcon() {
        if (previewPlayButton == null) {
            return;
        }
        boolean playing = ctx.playback.previewPlayingProperty().get();
        boolean loading = ctx.playback.previewLoadingProperty().get();
        if (loading) {
            ProgressIndicator spinner = new ProgressIndicator();
            spinner.setPrefSize(18, 18);
            spinner.setMaxSize(18, 18);
            spinner.getStyleClass().add("button-spinner-light");
            previewPlayButton.setGraphic(spinner);
        } else {
            previewPlayButton.setGraphic(Icons.icon(playing ? "pause" : "play", 21, "#FFFFFF"));
        }
    }
}
