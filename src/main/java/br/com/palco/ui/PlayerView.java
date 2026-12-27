package br.com.palco.ui;

import br.com.palco.AppContext;
import br.com.palco.domain.Video;
import br.com.palco.util.Formatters;
import javafx.application.Platform;
import javafx.beans.binding.Bindings;
import javafx.beans.property.LongProperty;
import javafx.collections.ListChangeListener;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Cursor;
import javafx.scene.control.Button;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.Slider;
import javafx.scene.control.ProgressIndicator;
import javafx.scene.control.ScrollPane;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.StackPane;
import javafx.scene.paint.Color;
import javafx.scene.layout.VBox;
import javafx.scene.shape.Rectangle;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * Tela "Ao vivo": mostra o mesmo vídeo que está sendo reproduzido na tela do
 * show e concentra os controles do telão (play, pause, parar, avançar, voltar
 * e encerrar). Quando nada está no ar, exibe apenas a mensagem de que nada
 * está sendo reproduzido na tela do show.
 */
public final class PlayerView extends VBox {
    private final AppContext ctx;
    private final MainWindow host;

    private final ImageView showMirrorImage = new ImageView();
    private final Label showTitle = new Label();
    private final Label showStatus = new Label();
    /** Resolução, formato, taxa da rede, taxa necessária, buffer e qualidade do show, em tempo real. */
    private final Label showTelemetry = new Label();
    /** Qualidade do vídeo no telão: "Automática" (a rede decide) ou uma altura fixa escolhida à mão. */
    private final ComboBox<String> showQuality = new ComboBox<>();
    private boolean updatingQuality;
    private String qualitySignature = "";
    private final Label showQueueInfo = new Label();
    private final Label showLiveBadge = new Label("NO AR");
    private final Label showTime = new Label("0:00");
    private final Label showLength = new Label("0:00");
    private final Label showVolumeLabel = new Label("80%");
    private final SeekBar showSeek = new SeekBar();
    private final Slider showVolume = new Slider(0, 100, 80);
    private Button showPlayButton;
    private Button showPrevButton;
    private Button showNextButton;
    private Button showMuteButton;
    private Button showCloseButton;
    private final VBox nextList = new VBox(8);
    private final Label nextEmpty = new Label("Nada na fila. Adicione vídeos pela busca para montar a sequência.");
    private final Label nextSummary = new Label();

    private final VBox liveContent;
    private final VBox emptyState;

    public PlayerView(AppContext ctx, MainWindow host) {
        this.ctx = ctx;
        this.host = host;
        setPadding(new Insets(20, 30, 10, 30));
        setSpacing(0);

        liveContent = buildLiveContent();
        emptyState = buildEmptyState();

        StackPane stack = new StackPane(liveContent, emptyState);
        VBox.setVgrow(stack, Priority.ALWAYS);
        stack.setMinHeight(0);
        liveContent.visibleProperty().bind(ctx.playback.showActiveProperty());
        liveContent.managedProperty().bind(ctx.playback.showActiveProperty());
        emptyState.visibleProperty().bind(ctx.playback.showActiveProperty().not());
        emptyState.managedProperty().bind(ctx.playback.showActiveProperty().not());
        getChildren().add(stack);

        updateShowPlayIcon();
        updateShowBadge();
        updateMuteIcon();
        rebuildNextList();

        ctx.playlist.items().addListener((ListChangeListener<Video>) change -> rebuildNextList());
        ctx.playlist.currentIndexProperty().addListener((obs, old, value) -> rebuildNextList());
        ctx.playback.showActiveProperty().addListener((obs, old, value) -> {
            updateShowPlayIcon();
            updateShowBadge();
            rebuildNextList();
        });
        ctx.playback.showLoadingProperty().addListener((obs, old, value) -> rebuildNextList());
        ctx.playback.showVideoProperty().addListener((obs, old, value) -> rebuildNextList());
    }

    /** Superfície onde o VLC espelha o vídeo que está no telão. */
    public ImageView mirrorImageView() {
        return showMirrorImage;
    }

    public void onShown() {
        Platform.runLater(() -> {
            updateShowPlayIcon();
            updateShowBadge();
            rebuildNextList();
            refreshQualityOptions();
        });
    }

    /** Alturas oferecidas no seletor de qualidade, até o máximo configurado na Administração. */
    private static final int[] QUALITY_HEIGHTS = {360, 480, 720, 1080, 1440, 2160};

    /** Reconstrói a lista do seletor se o máximo da Administração mudou e reflete a escolha atual. */
    private void refreshQualityOptions() {
        int maxHeight = ctx.settings().maxHeight;
        List<String> options = new ArrayList<>();
        options.add("Automática");
        List<Integer> heights = new ArrayList<>();
        for (int h : QUALITY_HEIGHTS) {
            if (h <= maxHeight) {
                heights.add(h);
            }
        }
        if (maxHeight > 0 && !heights.contains(maxHeight)) {
            heights.add(maxHeight);
            heights.sort(Integer::compareTo);
        }
        for (int h : heights) {
            options.add(h + "p");
        }
        String signature = String.join("|", options);
        if (!signature.equals(qualitySignature)) {
            qualitySignature = signature;
            updatingQuality = true;
            try {
                showQuality.getItems().setAll(options);
            } finally {
                updatingQuality = false;
            }
        }
        selectManualQuality(ctx.playback.showManualQualityProperty().get());
    }

    /** Marca no seletor a qualidade manual em vigor (0 = "Automática"). */
    private void selectManualQuality(int height) {
        String wanted = height <= 0 ? "Automática" : height + "p";
        String match = showQuality.getItems().contains(wanted) ? wanted : "Automática";
        if (!match.equals(showQuality.getValue())) {
            updatingQuality = true;
            try {
                showQuality.setValue(match);
            } finally {
                updatingQuality = false;
            }
        }
    }

    /** Altura em pixels de um item do seletor ("720p" → 720; "Automática" → 0). */
    static int qualityHeightOf(String label) {
        if (label == null) {
            return 0;
        }
        int end = 0;
        while (end < label.length() && Character.isDigit(label.charAt(end))) {
            end++;
        }
        if (end == 0) {
            return 0;
        }
        try {
            return Integer.parseInt(label.substring(0, end));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    // --------------------------------------------------------------- estados

    private VBox buildEmptyState() {
        VBox box = new VBox(14);
        box.setAlignment(Pos.CENTER);
        box.setPadding(new Insets(30, 20, 40, 20));

        StackPane iconCircle = new StackPane(Icons.icon("tv", 34, "#FF7A6E"));
        iconCircle.getStyleClass().add("empty-icon");
        iconCircle.setMinSize(86, 86);
        iconCircle.setPrefSize(86, 86);
        iconCircle.setMaxSize(86, 86);

        Label title = new Label("Nada sendo reproduzido na tela do show");
        title.getStyleClass().add("empty-title");
        title.setStyle("-fx-font-size: 23px;");
        title.setWrapText(true);
        title.setTextAlignment(javafx.scene.text.TextAlignment.CENTER);

        Label subtitle = new Label("Quando um vídeo estiver no ar, ele aparece aqui para você acompanhar e "
                + "controlar: pausar, continuar, avançar, voltar, parar e encerrar a tela do show.");
        subtitle.getStyleClass().add("empty-subtitle");
        subtitle.setWrapText(true);
        subtitle.setMaxWidth(560);
        subtitle.setTextAlignment(javafx.scene.text.TextAlignment.CENTER);

        Button goSearch = Ui.button("Ir para a busca", "search", "btn", "btn-primary");
        goSearch.setOnAction(event -> host.navigate("search"));
        Button goQueue = Ui.button("Abrir a fila", "queue", "btn", "btn-soft");
        goQueue.setOnAction(event -> host.navigate("queue"));
        HBox buttons = new HBox(10, goSearch, goQueue);
        buttons.setAlignment(Pos.CENTER);

        box.getChildren().addAll(iconCircle, title, subtitle, buttons);
        return box;
    }

    private VBox buildLiveContent() {
        VBox content = new VBox(16);
        content.setPadding(new Insets(2, 4, 26, 2));
        content.getChildren().addAll(buildShowPanel(), buildNextPanel());

        ScrollPane scroll = new ScrollPane(content);
        scroll.setFitToWidth(true);
        scroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
        scroll.getStyleClass().add("scroll-transparent");
        scroll.setMinHeight(0);
        VBox.setVgrow(scroll, Priority.ALWAYS);

        VBox holder = new VBox(scroll);
        VBox.setVgrow(scroll, Priority.ALWAYS);
        return holder;
    }

    // -------------------------------------------------------- painel do show

    private VBox buildShowPanel() {
        VBox panel = new VBox(12);
        panel.getStyleClass().addAll("panel", "live-panel");

        // Cabeçalho
        StackPane iconBox = new StackPane(Icons.icon("tv", 20, "#FF8B7E"));
        iconBox.getStyleClass().add("feature-icon");
        iconBox.setMinSize(40, 40);
        iconBox.setPrefSize(40, 40);
        iconBox.setMaxSize(40, 40);
        Label title = new Label("No ar na tela do show");
        title.getStyleClass().add("panel-title");
        Label subtitle = new Label("Você vê aqui o mesmo vídeo que está no telão e comanda tudo por aqui.");
        subtitle.getStyleClass().add("panel-subtitle");
        VBox heading = new VBox(2, title, subtitle);
        showLiveBadge.getStyleClass().add("live-badge");
        HBox header = new HBox(10, iconBox, heading, Ui.hspacer(), showLiveBadge);
        header.setAlignment(Pos.CENTER_LEFT);

        // Superfície espelhada: o VLC desenha aqui o mesmo vídeo do show, sem áudio.
        StackPane showSurface = buildSurface(showMirrorImage, 520);
        showSurface.getStyleClass().add("show-surface");
        showMirrorImage.visibleProperty().bind(ctx.playback.showActiveProperty());

        ProgressIndicator showSpinner = new ProgressIndicator();
        showSpinner.setPrefSize(36, 36);
        showSpinner.setMaxSize(36, 36);
        showSpinner.getStyleClass().add("accent-spinner");
        Label showLoadingLabel = new Label("Preparando o vídeo na tela do show...");
        showLoadingLabel.getStyleClass().add("overlay-title");
        VBox showLoadingOverlay = new VBox(10, showSpinner, showLoadingLabel);
        showLoadingOverlay.setAlignment(Pos.CENTER);
        showLoadingOverlay.getStyleClass().add("video-overlay");
        showLoadingOverlay.visibleProperty().bind(ctx.playback.showLoadingProperty());
        showLoadingOverlay.managedProperty().bind(ctx.playback.showLoadingProperty());
        showSurface.getChildren().add(showLoadingOverlay);

        // Controles
        showTitle.getStyleClass().add("live-title");
        showTitle.setWrapText(true);
        showTitle.textProperty().bind(Bindings.createStringBinding(() -> {
            Video v = ctx.playback.showVideoProperty().get();
            return v == null ? "Nada no ar agora" : v.displayTitle();
        }, ctx.playback.showVideoProperty(), ctx.playlist.items()));
        showTitle.setMaxWidth(Double.MAX_VALUE);

        showQueueInfo.getStyleClass().add("now-meta");
        showQueueInfo.textProperty().bind(Bindings.createStringBinding(() -> {
            Video v = ctx.playback.showVideoProperty().get();
            String base = "";
            int n = ctx.playlist.items().size();
            int i = ctx.playlist.currentIndex();
            if (n == 0) {
                base = "Fila vazia";
            } else if (i >= 0 && i < n) {
                base = "Vídeo " + (i + 1) + " de " + n + " na fila";
            } else {
                base = n + (n == 1 ? " vídeo na fila" : " vídeos na fila");
            }
            if (v != null && v.hasCustomLabel()) {
                return "Vídeo original: " + v.title + " · " + base;
            }
            return base;
        }, ctx.playlist.items(), ctx.playlist.currentIndexProperty(), ctx.playback.showVideoProperty()));
        showQueueInfo.setWrapText(true);

        showStatus.getStyleClass().add("show-status-line");
        showStatus.textProperty().bind(ctx.playback.showStatusProperty());

        showTelemetry.getStyleClass().add("show-telemetry");
        showTelemetry.setWrapText(true);
        showTelemetry.textProperty().bind(ctx.playback.showTelemetryProperty());
        showTelemetry.visibleProperty().bind(ctx.playback.showTelemetryProperty().isNotEmpty());
        showTelemetry.managedProperty().bind(showTelemetry.visibleProperty());

        Label qualityLabel = new Label("Qualidade");
        qualityLabel.getStyleClass().add("quality-row-label");
        showQuality.getStyleClass().add("palco-combo");
        showQuality.setPrefWidth(150);
        showQuality.setMaxWidth(Double.MAX_VALUE);
        Ui.tooltip(showQuality, "Qualidade do vídeo no telão. Automática: a rede decide sobe ou desce sozinha. "
                + "Ou escolha uma altura fixa — a troca prepara o buffer da nova qualidade antes, sem engasgo.");
        refreshQualityOptions();
        showQuality.setOnShowing(event -> refreshQualityOptions());
        showQuality.valueProperty().addListener((obs, old, value) -> {
            if (updatingQuality || value == null) {
                return;
            }
            ctx.playback.setShowQuality(qualityHeightOf(value));
        });
        ctx.playback.showManualQualityProperty().addListener((obs, old, value) -> selectManualQuality(value.intValue()));
        HBox qualityRow = new HBox(8, qualityLabel, showQuality);
        qualityRow.setAlignment(Pos.CENTER_LEFT);

        HBox showSeekRow = buildSeekRow(showTime, showLength, showSeek,
                ms -> ctx.playback.showSeek(ms), ctx.playback.showLengthProperty(), ctx.playback.showTimeProperty());

        showPrevButton = Ui.iconButton("previous", "Vídeo anterior (ou reiniciar se passou de 5 s)",
                "btn", "btn-soft", "btn-icon", "btn-round", "btn-live");
        showPrevButton.setOnAction(event -> ctx.playback.showPrevious());

        showPlayButton = Ui.iconButton("play", "Tocar / pausar na tela do show",
                "btn", "btn-primary", "btn-round", "btn-show-play");
        showPlayButton.setOnAction(event -> ctx.playback.showTogglePlay());
        showPlayButton.disableProperty().bind(ctx.playback.showLoadingProperty());
        ctx.playback.showPlayingProperty().addListener((obs, old, value) -> updateShowPlayIcon());
        ctx.playback.showLoadingProperty().addListener((obs, old, value) -> updateShowPlayIcon());

        showNextButton = Ui.iconButton("next", "Próximo vídeo da fila",
                "btn", "btn-soft", "btn-icon", "btn-round", "btn-live");
        showNextButton.setOnAction(event -> ctx.playback.showNext());

        showCloseButton = Ui.button("Encerrar show", "close", "btn", "btn-ghost", "btn-compact", "btn-danger-hover");
        showCloseButton.setOnAction(event -> ctx.playback.showStop());
        Ui.tooltip(showCloseButton, "Parar o vídeo, fechar a tela do show e voltar para a tela do operador");

        HBox transport = new HBox(10, showPrevButton, showPlayButton, showNextButton, Ui.hspacer(), showCloseButton);
        transport.setAlignment(Pos.CENTER_LEFT);

        showMuteButton = Ui.iconButton("volume", "Silenciar / reativar áudio do show",
                "btn", "btn-ghost", "btn-icon", "btn-small");
        showMuteButton.setOnAction(event -> ctx.playback.showToggleMute());
        ctx.playback.showMutedProperty().addListener((obs, old, value) -> updateMuteIcon());

        showVolume.setPrefWidth(180);
        showVolume.setMinWidth(100);
        showVolume.getStyleClass().add("volume-slider");
        showVolume.setValue(ctx.playback.showVolumeProperty().get());
        showVolume.valueProperty().addListener((obs, old, value) -> {
            ctx.playback.showSetVolume(value.doubleValue());
            showVolumeLabel.setText(Math.round(value.doubleValue()) + "%");
        });
        ctx.playback.showVolumeProperty().addListener((obs, old, value) -> {
            if (Math.abs(showVolume.getValue() - value.doubleValue()) > 0.01) {
                showVolume.setValue(value.doubleValue());
            }
            showVolumeLabel.setText(Math.round(value.doubleValue()) + "%");
        });
        showVolumeLabel.getStyleClass().add("volume-value");
        Ui.tooltip(showVolume, "Volume da tela do show");

        HBox volumeRow = new HBox(7, showMuteButton, showVolume, showVolumeLabel);
        volumeRow.setAlignment(Pos.CENTER_LEFT);

        Label hint = new Label("A tela do show não tem controles nem cursor. Play, pause, avançar, voltar, parar e "
                + "encerrar são feitos somente por esta tela.");
        hint.getStyleClass().add("hint-text");
        hint.setWrapText(true);

        VBox controls = new VBox(10, showTitle, showQueueInfo, showStatus, showTelemetry, qualityRow, showSeekRow,
                transport, volumeRow, hint);
        controls.setMinWidth(310);
        controls.setPrefWidth(340);
        controls.setMaxWidth(380);
        HBox.setHgrow(showSurface, Priority.ALWAYS);

        HBox body = new HBox(20, showSurface, controls);
        body.setAlignment(Pos.TOP_LEFT);

        panel.getChildren().addAll(header, body);
        return panel;
    }

    private VBox buildNextPanel() {
        VBox panel = new VBox(9);
        panel.getStyleClass().add("panel");

        Label nextTitle = new Label("A seguir na fila");
        nextTitle.getStyleClass().add("panel-title");
        Button openQueue = Ui.button("Abrir fila", "queue", "btn", "btn-ghost", "btn-compact");
        openQueue.setOnAction(event -> host.navigate("queue"));
        HBox nextHeader = new HBox(8, nextTitle, Ui.hspacer(), openQueue);
        nextHeader.setAlignment(Pos.CENTER_LEFT);

        nextSummary.getStyleClass().add("next-summary");
        nextEmpty.getStyleClass().add("next-empty");
        nextEmpty.setWrapText(true);
        nextList.setFillWidth(true);
        panel.getChildren().addAll(nextHeader, nextSummary, nextList, nextEmpty);
        return panel;
    }

    private void rebuildNextList() {
        nextList.getChildren().clear();
        List<Video> items = ctx.playlist.items();
        boolean active = ctx.playback.showActiveProperty().get();
        int current = ctx.playlist.currentIndex();
        int start = active ? current + 1 : Math.max(0, current);
        int total = items.size();

        if (total == 0 || start >= total) {
            nextList.setVisible(false);
            nextList.setManaged(false);
            nextEmpty.setVisible(true);
            nextEmpty.setManaged(true);
            if (total == 0) {
                nextEmpty.setText("Nada na fila. Adicione vídeos pela busca para montar a sequência.");
                nextSummary.setText("");
            } else if (active) {
                nextEmpty.setText("Este é o último vídeo da fila. Adicione mais vídeos pela busca.");
                nextSummary.setText("Último item da fila no ar");
            } else {
                nextEmpty.setText("");
                nextSummary.setText("");
            }
            return;
        }

        nextEmpty.setVisible(false);
        nextEmpty.setManaged(false);
        nextList.setVisible(true);
        nextList.setManaged(true);
        int remaining = total - start;
        nextSummary.setText(remaining + (remaining == 1 ? " vídeo pronto para entrar no ar" : " vídeos prontos para entrar no ar"));

        int shown = 0;
        for (int i = start; i < total && shown < 4; i++, shown++) {
            nextList.getChildren().add(buildNextRow(i, items.get(i)));
        }
    }

    private HBox buildNextRow(int index, Video video) {
        HBox row = new HBox(10);
        row.setAlignment(Pos.CENTER_LEFT);
        row.getStyleClass().add("next-row");

        Label number = new Label(String.format("%02d", index + 1));
        number.getStyleClass().add("next-index");

        StackPane thumb = new StackPane();
        thumb.getStyleClass().add("next-thumb");
        thumb.setMinSize(84, 48);
        thumb.setPrefSize(84, 48);
        thumb.setMaxSize(84, 48);
        Label placeholder = new Label("▶");
        placeholder.getStyleClass().add("queue-thumb-placeholder");
        ImageView imageView = new ImageView();
        imageView.setFitWidth(84);
        imageView.setFitHeight(48);
        imageView.setPreserveRatio(true);
        imageView.setSmooth(true);
        imageView.setVisible(false);
        Rectangle clip = new Rectangle(84, 48);
        clip.setArcWidth(14);
        clip.setArcHeight(14);
        thumb.setClip(clip);
        thumb.getChildren().addAll(placeholder, imageView);
        ctx.thumbnails.load(video, image -> showImage(imageView, image));

        Label title = new Label(video.displayTitle());
        title.getStyleClass().add("next-item-title");
        title.setWrapText(true);
        title.setMaxHeight(34);
        title.setTextOverrun(javafx.scene.control.OverrunStyle.ELLIPSIS);
        Ui.tooltip(title, video.hasCustomLabel() ? video.displayTitle() + "\n" + video.title : video.title);
        String channel = video.channel == null || video.channel.isBlank() ? "YouTube" : video.channel;
        String duration = video.durationLabel();
        String metaText = video.hasCustomLabel()
                ? video.title
                : channel + (duration.isBlank() ? "" : " · " + duration);
        Label meta = new Label(metaText);
        meta.getStyleClass().add("next-item-meta");
        meta.setMaxWidth(Double.MAX_VALUE);
        VBox info = new VBox(2, title, meta);
        info.setMinWidth(0);
        HBox.setHgrow(info, Priority.ALWAYS);

        Button play = Ui.iconButton("cast", "Tocar agora este vídeo na tela do show",
                "btn", "btn-primary", "btn-icon", "btn-tiny");
        play.setOnAction(event -> ctx.playback.startShowAt(index));

        row.getChildren().addAll(number, thumb, info, play);
        row.setCursor(Cursor.HAND);
        row.setOnMouseClicked(event -> {
            if (event.getTarget() != play) {
                ctx.playback.startShowAt(index);
            }
        });
        return row;
    }

    private StackPane buildSurface(ImageView imageView, double minWidth) {
        StackPane surface = new StackPane();
        surface.getStyleClass().add("video-surface");
        surface.setMinWidth(minWidth);
        surface.setPrefWidth(minWidth);
        surface.setMaxWidth(Double.MAX_VALUE);
        surface.prefHeightProperty().bind(surface.widthProperty().multiply(9.0 / 16.0));
        surface.minHeightProperty().bind(surface.widthProperty().multiply(9.0 / 16.0));
        surface.maxHeightProperty().bind(surface.widthProperty().multiply(9.0 / 16.0));

        imageView.setPreserveRatio(true);
        imageView.setSmooth(true);
        imageView.setManaged(false);
        imageView.fitWidthProperty().bind(surface.widthProperty());
        imageView.fitHeightProperty().bind(surface.heightProperty());
        // Fade-out do fim do vídeo: o Ao vivo (e o espelho, no modo tradicional)
        // escurece junto com o telão e com o som.
        Rectangle fade = new Rectangle();
        fade.setFill(Color.BLACK);
        fade.setMouseTransparent(true);
        fade.setManaged(false);
        fade.widthProperty().bind(surface.widthProperty());
        fade.heightProperty().bind(surface.heightProperty());
        fade.opacityProperty().bind(ctx.playback.showFadeProperty());
        surface.getChildren().addAll(imageView, fade);
        return surface;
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
        bar.bufferedProperty().bind(ctx.playback.showBufferedProperty());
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

    private void updateShowPlayIcon() {
        if (showPlayButton == null) {
            return;
        }
        boolean playing = ctx.playback.showPlayingProperty().get();
        boolean active = ctx.playback.showActiveProperty().get();
        boolean loading = ctx.playback.showLoadingProperty().get();
        if (loading) {
            ProgressIndicator spinner = new ProgressIndicator();
            spinner.setPrefSize(24, 24);
            spinner.setMaxSize(24, 24);
            spinner.getStyleClass().add("button-spinner-light");
            showPlayButton.setGraphic(spinner);
        } else {
            showPlayButton.setGraphic(Icons.icon(playing ? "pause" : "play", 26, "#FFFFFF"));
        }
        Ui.tooltip(showPlayButton, !active ? "Iniciar a fila na tela do show"
                : playing ? "Pausar na tela do show" : "Retomar na tela do show");
    }

    private void updateShowBadge() {
        boolean active = ctx.playback.showActiveProperty().get();
        showLiveBadge.setText(active ? "NO AR" : "FORA DO AR");
        showLiveBadge.getStyleClass().removeAll("on", "off");
        showLiveBadge.getStyleClass().add(active ? "on" : "off");
    }

    private void updateMuteIcon() {
        if (showMuteButton == null) {
            return;
        }
        boolean muted = ctx.playback.showMutedProperty().get();
        showMuteButton.setGraphic(Icons.icon(muted ? "mute" : "volume", 16, muted ? "#FF7A6E" : Ui.SOFT));
    }

    private static void showImage(ImageView view, Image image) {
        if (image != null && !image.isError()) {
            view.setImage(image);
            view.setVisible(true);
        }
    }
}
