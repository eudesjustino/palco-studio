package br.com.palco.ui;

import br.com.palco.AppContext;
import br.com.palco.domain.Video;
import javafx.animation.PauseTransition;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Cursor;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.scene.shape.Rectangle;
import javafx.util.Duration;

import java.util.List;

/**
 * Linha de resultado da busca no estilo da lista do YouTube: miniatura à
 * esquerda, título, canal, visualizações e ações (prévia, show, fila, copiar
 * link). O download não fica aqui: ele é feito na tela Fila, onde o progresso
 * e o arquivo baixado aparecem junto do restante da programação.
 */
public final class VideoCard extends HBox {
    private static final double THUMB_WIDTH = 246;
    private static final double THUMB_HEIGHT = 138;

    private final AppContext ctx;
    private final MainWindow host;
    private final Video video;

    private final ImageView imageView = new ImageView();
    private final Label queueBadge = new Label("NA FILA");
    private final Label downloadedBadge = new Label("BAIXADO");
    private final PrepBadge prepBadge;
    private final Button queueButton;
    private final PauseTransition prefetchDelay = new PauseTransition(Duration.millis(120));

    public VideoCard(AppContext ctx, MainWindow host, Video video) {
        this.ctx = ctx;
        this.host = host;
        this.video = video;
        getStyleClass().add("video-row");
        setSpacing(18);
        setAlignment(Pos.TOP_LEFT);
        setPadding(new Insets(12));

        // ---------------------------------------------------------- miniatura
        StackPane thumb = new StackPane();
        thumb.getStyleClass().add("row-thumb");
        thumb.setMinSize(THUMB_WIDTH, THUMB_HEIGHT);
        thumb.setPrefSize(THUMB_WIDTH, THUMB_HEIGHT);
        thumb.setMaxSize(THUMB_WIDTH, THUMB_HEIGHT);

        Region placeholder = new Region();
        placeholder.getStyleClass().add("thumb-placeholder");
        Label filmIcon = new Label("▶");
        filmIcon.getStyleClass().add("thumb-placeholder-icon");
        StackPane placeholderBox = new StackPane(filmIcon);
        placeholderBox.getStyleClass().add("thumb-placeholder-box");

        imageView.setPreserveRatio(true);
        imageView.setSmooth(true);
        imageView.setFitWidth(THUMB_WIDTH);
        imageView.setFitHeight(THUMB_HEIGHT);
        imageView.setVisible(false);

        Rectangle clip = new Rectangle(THUMB_WIDTH, THUMB_HEIGHT);
        clip.setArcWidth(24);
        clip.setArcHeight(24);
        thumb.setClip(clip);

        HBox tags = new HBox(6);
        tags.setAlignment(Pos.TOP_LEFT);
        queueBadge.getStyleClass().addAll("thumb-tag", "tag-queue");
        downloadedBadge.getStyleClass().addAll("thumb-tag", "tag-downloaded");
        queueBadge.setVisible(false);
        queueBadge.setManaged(false);
        downloadedBadge.setVisible(false);
        downloadedBadge.setManaged(false);
        tags.getChildren().addAll(queueBadge, downloadedBadge);
        StackPane.setAlignment(tags, Pos.TOP_LEFT);
        StackPane.setMargin(tags, new Insets(8));

        Label durationLabel = null;
        String durationText = video.durationLabel();
        if (!durationText.isBlank()) {
            durationLabel = new Label(durationText);
            durationLabel.getStyleClass().add("thumb-duration");
            if (video.live) {
                durationLabel.getStyleClass().add("live");
            }
            StackPane.setAlignment(durationLabel, Pos.BOTTOM_RIGHT);
            StackPane.setMargin(durationLabel, new Insets(8));
        }
        thumb.getChildren().addAll(placeholder, placeholderBox, imageView, tags);
        if (durationLabel != null) {
            thumb.getChildren().add(durationLabel);
        }
        thumb.setCursor(Cursor.HAND);
        thumb.setOnMouseClicked(event -> playPreview());

        // ------------------------------------------------------------- textos
        Label title = new Label(video.title);
        title.getStyleClass().add("row-title");
        title.setWrapText(true);
        title.setMaxWidth(Double.MAX_VALUE);
        title.setCursor(Cursor.HAND);
        title.setOnMouseClicked(event -> playPreview());
        Ui.tooltip(title, video.title);

        HBox meta = new HBox(6);
        meta.setAlignment(Pos.CENTER_LEFT);
        String channel = video.channel == null || video.channel.isBlank() ? "YouTube" : video.channel;
        Label channelLabel = new Label(channel);
        channelLabel.getStyleClass().add("row-channel");
        meta.getChildren().add(channelLabel);
        String views = video.viewsLabel();
        if (!views.isBlank()) {
            Label dot = new Label("•");
            dot.getStyleClass().add("card-dot");
            Label viewsLabel = new Label(views);
            viewsLabel.getStyleClass().add("row-views");
            meta.getChildren().addAll(dot, viewsLabel);
        }
        if (video.live) {
            Label dot = new Label("•");
            dot.getStyleClass().add("card-dot");
            Label live = new Label("AO VIVO");
            live.getStyleClass().add("row-live");
            meta.getChildren().addAll(dot, live);
        }
        prepBadge = new PrepBadge(ctx.playback.prepStateProperty(video.id));
        meta.getChildren().add(prepBadge);

        // ------------------------------------------------------------- ações
        Button previewButton = Ui.button("Prévia", "play", "btn", "btn-soft", "btn-compact");
        previewButton.setOnAction(event -> playPreview());
        Ui.tooltip(previewButton, "Tocar só na tela do operador para conferir");

        Button showButton = Ui.button("Tocar no show", "cast", "btn", "btn-primary", "btn-compact");
        showButton.setOnAction(event -> {
            ctx.playback.playOnShow(video);
            // Além de tocar no telão, leva o operador para a aba "Ao vivo" para
            // acompanhar o que está sendo mostrado.
            host.navigate("player");
        });
        Ui.tooltip(showButton, "Tocar agora na tela do show (fullscreen) e abrir a aba Ao vivo");

        queueButton = Ui.button("Fila", "plus", "btn", "btn-ghost", "btn-compact");
        queueButton.setOnAction(event -> {
            if (ctx.playlist.add(video)) {
                host.toast("Adicionado à fila: " + video.title, ToastType.INFO);
                refreshState();
            }
        });
        Ui.tooltip(queueButton, "Adicionar à fila (o download é feito na tela Fila)");

        Button linkButton = Ui.iconButton("link", "Copiar link do vídeo", "btn", "btn-ghost", "btn-icon", "btn-compact");
        linkButton.setOnAction(event -> copyLink());

        HBox actions = new HBox(8);
        actions.setAlignment(Pos.CENTER_LEFT);
        actions.getChildren().addAll(previewButton, showButton, queueButton, linkButton);

        VBox info = new VBox(7);
        info.setMinWidth(0);
        HBox.setHgrow(info, Priority.ALWAYS);
        info.getChildren().addAll(title, meta, actions);

        getChildren().addAll(thumb, info);
        refreshState();
        ctx.thumbnails.load(video, this::setThumbnail);

        // Passar o mouse sobre um resultado o coloca na frente do preparo (link
        // + janela de partida no cache local; com o show parado, o player já
        // fica armado com ele). Vale para qualquer resultado visível.
        prefetchDelay.setOnFinished(event -> ctx.playback.hoverPrep(video));
        setOnMouseEntered(event -> prefetchDelay.playFromStart());
        setOnMouseExited(event -> {
            prefetchDelay.stop();
            if (!Hover.pointerInside(this)) {
                ctx.playback.hoverPrep(null);
            }
        });
    }

    private void playPreview() {
        ctx.playback.playPreview(video);
        host.showPreviewModal();
    }

    /** Copia o link do vídeo (ou o caminho do arquivo, se for um vídeo local). */
    private void copyLink() {
        String link = video.isLocalFile() ? video.localPath : video.watchUrl();
        Ui.copyToClipboard(link);
        host.toast("Link copiado: " + link, ToastType.INFO);
    }

    private void setThumbnail(Image image) {
        if (image == null || image.isError()) {
            return;
        }
        imageView.setImage(image);
        imageView.setVisible(true);
    }

    /** Atualiza os selos e o botão de fila conforme o estado do vídeo. */
    public void refreshState() {
        boolean inQueue = ctx.playlist.contains(video.id);
        queueBadge.setVisible(inQueue);
        queueBadge.setManaged(inQueue);
        if (inQueue) {
            queueButton.setText("Na fila");
            queueButton.setGraphic(Icons.icon("check", 15, "#5BE49B"));
            queueButton.setDisable(true);
            Ui.tooltip(queueButton, "Já está na fila — baixe pela tela Fila");
        } else {
            queueButton.setText("Fila");
            queueButton.setGraphic(Icons.icon("plus", 15, Ui.SOFT));
            queueButton.setDisable(false);
            Ui.tooltip(queueButton, "Adicionar à fila (o download é feito na tela Fila)");
        }
        boolean downloaded = ctx.downloadStore.isDownloaded(video.id);
        downloadedBadge.setVisible(downloaded);
        downloadedBadge.setManaged(downloaded);
    }

    public Video video() {
        return video;
    }
}
