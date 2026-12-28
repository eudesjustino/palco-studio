package br.com.palco.ui;

import br.com.palco.AppContext;
import br.com.palco.domain.DownloadProgress;
import br.com.palco.domain.Video;
import br.com.palco.ytdlp.YouTubeLinks;
import br.com.palco.ytdlp.YouTubeMetadata;
import javafx.animation.PauseTransition;
import javafx.application.Platform;
import javafx.beans.value.ChangeListener;
import javafx.collections.ListChangeListener;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.stage.FileChooser;
import javafx.scene.control.Label;
import javafx.scene.control.ProgressBar;
import javafx.scene.control.ProgressIndicator;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.TextField;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.scene.shape.Rectangle;
import javafx.util.Duration;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Locale;
import java.util.Optional;

/**
 * Sequência de reprodução: o operador reorganiza, remove, renomeia e dispara
 * vídeos para a prévia ou para a tela do show. Também é possível adicionar um
 * vídeo colando o link do YouTube, com miniatura e título personalizado.
 */
public final class QueueView extends VBox {
    private final AppContext ctx;
    private final MainWindow host;
    private final Label summary = new Label();
    private final Button playButton;
    private final Button clearButton;
    private final Button linkButton;
    private final VBox list = new VBox(10);
    private final ScrollPane scroll;
    private final VBox emptyState;
    /** Controles de download de cada linha da fila (vídeo -> barra/porcentagem/botão). */
    private final Map<String, DownloadUi> downloadUis = new HashMap<>();
    private final Map<String, String> titles = new ConcurrentHashMap<>();
    /** Um selo de preparo por vídeo (reaproveitado a cada reconstrução da lista). */
    private final Map<String, PrepBadge> prepBadges = new HashMap<>();
    /** Espera a rolagem parar para recalcular as linhas visíveis no preparo. */
    private final javafx.animation.PauseTransition prepDebounce =
            new javafx.animation.PauseTransition(javafx.util.Duration.millis(150));
    /** Teto de linhas visíveis informadas de uma vez. */
    private static final int PREP_VISIBLE_MAX = 10;

    private static final class DownloadUi {
        final Video video;
        final Button button;
        final HBox box;
        final ProgressBar bar;
        final Label percent;

        DownloadUi(Video video, Button button, HBox box, ProgressBar bar, Label percent) {
            this.video = video;
            this.button = button;
            this.box = box;
            this.bar = bar;
            this.percent = percent;
        }
    }

    public QueueView(AppContext ctx, MainWindow host) {
        this.ctx = ctx;
        this.host = host;
        setSpacing(14);
        setPadding(new Insets(22, 30, 16, 30));

        summary.getStyleClass().add("section-subtitle");

        playButton = Ui.button("Tocar sequência", "cast", "btn", "btn-primary");
        playButton.setOnAction(event -> {
            boolean hasItems = !ctx.playlist.items().isEmpty();
            ctx.playback.playQueue();
            if (hasItems) {
                // Leva o operador para a aba "Ao vivo" para acompanhar o telão.
                host.navigate("player");
            }
        });
        Ui.tooltip(playButton, "Iniciar a fila na tela do show, a partir do primeiro vídeo (abre a aba Ao vivo)");

        linkButton = Ui.button("Adicionar vídeo", "plus", "btn", "btn-soft");
        linkButton.setOnAction(event -> openLinkDialog());
        Ui.tooltip(linkButton, "Adicionar à fila por link do YouTube ou escolhendo um arquivo do computador");

        clearButton = Ui.button("Limpar", "trash", "btn", "btn-ghost");
        clearButton.setOnAction(event -> {
            if (ctx.playlist.items().isEmpty()) {
                return;
            }
            if (ctx.playback.showActiveProperty().get()) {
                ctx.playback.showStop();
            }
            boolean deleted = false;
            for (Video item : List.copyOf(ctx.playlist.items())) {
                if (ctx.downloadService.isDownloading(item.id)) {
                    ctx.downloadService.cancel(item.id);
                }
                if (ctx.downloadStore.isDownloaded(item.id)) {
                    ctx.downloadStore.remove(item.id, true);
                    ctx.streamResolver.invalidate(item.id);
                    deleted = true;
                }
            }
            ctx.playlist.clear();
            host.toast(deleted ? "Fila limpa e arquivos baixados apagados." : "Fila limpa.", ToastType.INFO);
        });

        HBox top = new HBox(10, summary, Ui.hspacer(), linkButton, clearButton, playButton);
        top.setAlignment(Pos.CENTER_LEFT);

        HBox info = new HBox(10);
        info.setAlignment(Pos.CENTER_LEFT);
        info.getStyleClass().add("info-strip");
        info.getChildren().addAll(
                Icons.icon("info", 17, "#8FD6FF"),
                wrapLabel("A tela do show é controlada por esta tela: play, pause, avançar, voltar e fechar. "
                        + "Ela abre em fullscreen automaticamente quando um vídeo começa.", "info-strip-text")
        );

        list.setPadding(new Insets(2, 4, 26, 2));
        scroll = new ScrollPane(list);
        scroll.setFitToWidth(true);
        scroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
        scroll.getStyleClass().add("scroll-transparent");

        emptyState = buildEmptyState();

        StackPane content = new StackPane(scroll, emptyState);
        VBox.setVgrow(content, Priority.ALWAYS);
        content.setMinHeight(0);

        getChildren().addAll(top, info, content);

        ctx.playlist.items().addListener((ListChangeListener<Video>) change -> rebuild());
        ctx.playlist.currentIndexProperty().addListener((obs, old, value) -> rebuild());
        ChangeListener<Boolean> showStateListener = (obs, old, value) -> rebuild();
        ctx.playback.showActiveProperty().addListener(showStateListener);
        ctx.playback.showLoadingProperty().addListener(showStateListener);
        ctx.downloadStore.addListener(() -> Platform.runLater(this::rebuild));
        // O progresso do download aparece em tempo real na fila (venha ele da busca ou da própria fila).
        ctx.downloadService.addStateListener(progress -> Platform.runLater(() -> onDownloadEvent(progress)));
        // Preparo preditivo: as linhas visíveis (e o próximo item, que o
        // PlaybackService já coloca na frente) entram na fila de preparo; o
        // resto da Fila é preparado em segundo plano.
        prepDebounce.setOnFinished(event -> updatePrepWindow());
        scroll.vvalueProperty().addListener((obs, old, value) -> prepDebounce.playFromStart());
        scroll.viewportBoundsProperty().addListener((obs, old, value) -> prepDebounce.playFromStart());
        visibleProperty().addListener((obs, was, now) -> {
            if (now) {
                Platform.runLater(this::updatePrepWindow);
            } else {
                ctx.playback.setQueueVisible(List.of());
                ctx.playback.hoverPrep(null);
            }
        });
        rebuild();
    }

    public void onShown() {
        rebuild();
        Platform.runLater(this::updatePrepWindow);
    }

    /**
     * Informa ao preparo quais linhas da Fila estão visíveis, na ordem da
     * tela. O próximo item da Fila (o que toca em seguida) e o resto ficam a
     * cargo do PlaybackService.
     */
    private void updatePrepWindow() {
        if (!isVisible() || scroll.getScene() == null) {
            return;
        }
        javafx.geometry.Bounds viewport = scroll.localToScene(scroll.getBoundsInLocal());
        if (viewport == null || viewport.getHeight() <= 0) {
            return;
        }
        List<Video> items = ctx.playlist.items();
        List<Video> visible = new ArrayList<>();
        for (int i = 0; i < list.getChildren().size() && i < items.size(); i++) {
            Node row = list.getChildren().get(i);
            javafx.geometry.Bounds b = row.localToScene(row.getBoundsInLocal());
            if (b == null || b.getHeight() <= 0) {
                continue;
            }
            if (b.getMaxY() > viewport.getMinY() + 4 && b.getMinY() < viewport.getMaxY() - 4) {
                visible.add(items.get(i));
                if (visible.size() >= PREP_VISIBLE_MAX) {
                    break;
                }
            }
        }
        ctx.playback.setQueueVisible(visible);
    }

    private void rebuild() {
        List<Video> items = ctx.playlist.items();
        int count = items.size();
        boolean active = ctx.playback.showActiveProperty().get();
        int current = ctx.playlist.currentIndex();
        playButton.setDisable(count == 0);
        clearButton.setDisable(count == 0);

        if (count == 0) {
            summary.setText("Nenhum vídeo na fila");
        } else {
            long seconds = 0;
            for (Video v : items) {
                if (!v.live && v.durationSeconds > 0) {
                    seconds += v.durationSeconds;
                }
            }
            String extra = seconds > 0 ? " · " + totalDuration(seconds) : "";
            summary.setText(count + (count == 1 ? " vídeo" : " vídeos") + extra);
        }

        boolean hasItems = count > 0;
        scroll.setVisible(hasItems);
        scroll.setManaged(hasItems);
        emptyState.setVisible(!hasItems);
        emptyState.setManaged(!hasItems);
        list.getChildren().clear();
        downloadUis.clear();
        if (!hasItems) {
            prepBadges.clear();
            ctx.playback.setQueueVisible(List.of());
            return;
        }
        java.util.Set<String> ids = new java.util.HashSet<>();
        for (Video v : items) {
            ids.add(v.id);
        }
        prepBadges.keySet().retainAll(ids);
        for (int i = 0; i < count; i++) {
            list.getChildren().add(buildRow(i, items.get(i), i == current, active));
        }
        Platform.runLater(() -> {
            list.applyCss();
            list.layout();
            updatePrepWindow();
        });
    }

    private HBox buildRow(int index, Video video, boolean isCurrent, boolean showActive) {
        HBox row = new HBox(14);
        row.setAlignment(Pos.CENTER_LEFT);
        row.getStyleClass().add("queue-row");
        if (isCurrent) {
            row.getStyleClass().add("current");
        }
        if (isCurrent && showActive) {
            row.getStyleClass().add("playing");
        }

        Label number = new Label(String.format(Locale.ROOT, "%02d", index + 1));
        number.getStyleClass().add("queue-index");
        if (isCurrent) {
            number.getStyleClass().add("current-index");
        }

        // miniatura
        StackPane thumb = new StackPane();
        thumb.getStyleClass().add("queue-thumb");
        thumb.setMinSize(136, 76);
        thumb.setPrefSize(136, 76);
        thumb.setMaxSize(136, 76);
        Label placeholder = new Label("▶");
        placeholder.getStyleClass().add("queue-thumb-placeholder");
        if (video.isLocalFile()) {
            placeholder.setText("");
            placeholder.setGraphic(Icons.icon("folder", 26, "#FF8B7E"));
        }
        ImageView imageView = new ImageView();
        imageView.setFitWidth(136);
        imageView.setFitHeight(76);
        imageView.setPreserveRatio(true);
        imageView.setSmooth(true);
        imageView.setVisible(false);
        Rectangle clip = new Rectangle(136, 76);
        clip.setArcWidth(20);
        clip.setArcHeight(20);
        thumb.setClip(clip);
        thumb.getChildren().addAll(placeholder, imageView);
        ctx.thumbnails.load(video, image -> showImage(imageView, image));
        String duration = video.durationLabel();
        if (!duration.isBlank()) {
            Label durationLabel = new Label(duration);
            durationLabel.getStyleClass().add("queue-thumb-duration");
            if (video.live) {
                durationLabel.getStyleClass().add("live");
            }
            StackPane.setAlignment(durationLabel, Pos.BOTTOM_RIGHT);
            StackPane.setMargin(durationLabel, new Insets(6));
            thumb.getChildren().add(durationLabel);
        }

        // informações
        VBox info = new VBox(5);
        HBox.setHgrow(info, Priority.ALWAYS);
        info.setMinWidth(0);

        HBox badges = new HBox(6);
        badges.setAlignment(Pos.CENTER_LEFT);
        if (isCurrent && showActive) {
            boolean loading = ctx.playback.showLoadingProperty().get();
            badges.getChildren().add(tag(loading ? "PREPARANDO" : "TOCANDO AGORA", "tag-live"));
        } else if (isCurrent) {
            badges.getChildren().add(tag("SELECIONADO", "tag-selected"));
        }
        if (video.isLocalFile()) {
            badges.getChildren().add(tag("ARQUIVO DO COMPUTADOR", "tag-selected"));
        } else if (ctx.downloadStore.isDownloaded(video.id)) {
            badges.getChildren().add(tag("BAIXADO", "tag-downloaded-row"));
        }
        if (video.live) {
            badges.getChildren().add(tag("AO VIVO", "tag-live"));
        }
        // Pino efetivo: o item fixado na Fila ou qualquer item com o modo culto ligado.
        boolean pinnedNow = video.pinned || ctx.playback.cache().pinned(video.id);
        if (pinnedNow) {
            badges.getChildren().add(tag("FIXADO NO CACHE", "tag-selected"));
        }
        if (!badges.getChildren().isEmpty()) {
            info.getChildren().add(badges);
        }

        Label title = new Label(video.displayTitle());
        title.getStyleClass().add("queue-title");
        title.setWrapText(true);
        title.setMaxHeight(40);
        title.setTextOverrun(javafx.scene.control.OverrunStyle.ELLIPSIS);
        Ui.tooltip(title, video.hasCustomLabel() ? video.displayTitle() + "\n" + video.title : video.title);
        info.getChildren().add(title);

        if (video.hasCustomLabel()) {
            Label original = new Label("Vídeo original: " + video.title);
            original.getStyleClass().add("queue-original-title");
            original.setMaxWidth(Double.MAX_VALUE);
            original.setTextOverrun(javafx.scene.control.OverrunStyle.ELLIPSIS);
            Ui.tooltip(original, video.title);
            info.getChildren().add(original);
        }

        HBox meta = new HBox(6);
        meta.setAlignment(Pos.CENTER_LEFT);
        String channel = video.channel == null || video.channel.isBlank() ? "YouTube" : video.channel;
        Label channelLabel = new Label(channel);
        channelLabel.getStyleClass().add("queue-meta");
        channelLabel.setMaxWidth(220);
        meta.getChildren().add(channelLabel);
        String views = video.viewsLabel();
        if (!views.isBlank()) {
            Label dot = new Label("•");
            dot.getStyleClass().add("card-dot");
            Label viewsLabel = new Label(views);
            viewsLabel.getStyleClass().add("queue-meta");
            meta.getChildren().addAll(dot, viewsLabel);
        }
        info.getChildren().add(meta);
        PrepBadge prepBadge = prepBadges.computeIfAbsent(video.id,
                id -> new PrepBadge(ctx.playback.prepStateProperty(id)));
        meta.getChildren().add(prepBadge);

        // ações
        Button up = Ui.iconButton("arrow-up", "Mover para cima", "btn", "btn-ghost", "btn-icon", "btn-small");
        up.setDisable(index == 0);
        up.setOnAction(event -> ctx.playlist.move(index, index - 1));

        Button down = Ui.iconButton("arrow-down", "Mover para baixo", "btn", "btn-ghost", "btn-icon", "btn-small");
        down.setDisable(index == ctx.playlist.items().size() - 1);
        down.setOnAction(event -> ctx.playlist.move(index, index + 1));

        Button edit = Ui.iconButton("edit", "Definir um título para este item da fila (ex.: Louvor especial: Adriana, Provia e Verde)",
                "btn", "btn-ghost", "btn-icon", "btn-small");
        edit.setOnAction(event -> openTitleDialog(video));

        Button preview = Ui.iconButton("play", "Tocar na prévia do operador", "btn", "btn-soft", "btn-icon", "btn-small");
        preview.setOnAction(event -> {
            ctx.playback.playPreview(video);
            host.showPreviewModal();
        });

        Button show = Ui.iconButton("cast", "Tocar agora na tela do show", "btn", "btn-primary", "btn-icon", "btn-small");
        show.setOnAction(event -> {
            ctx.playback.startShowAt(index);
            // Leva o operador para a aba "Ao vivo" para acompanhar o telão.
            host.navigate("player");
        });

        Button copyLink = Ui.iconButton("link", "Copiar link do vídeo", "btn", "btn-ghost", "btn-icon", "btn-small");
        copyLink.setOnAction(event -> {
            String link = video.isLocalFile() ? video.localPath : video.watchUrl();
            Ui.copyToClipboard(link);
            host.toast("Link copiado: " + link, ToastType.INFO);
        });

        Button pin = pinnedNow
                ? Ui.iconButton("pin", "Fixado no cache local: guarda o vídeo inteiro e não sai por espaço", "btn", "btn-soft", "btn-icon", "btn-small")
                : Ui.iconButton("pin", "Fixar no cache local: guarda o vídeo inteiro e não sai por espaço", "btn", "btn-ghost", "btn-icon", "btn-small");
        pin.setOnAction(event -> {
            if (ctx.playback.cultoMode()) {
                host.toast("Modo culto ligado: todos os itens da Fila estão fixados. Desligue o modo culto na Administração para soltar.",
                        ToastType.INFO);
                return;
            }
            boolean pinned = ctx.playback.togglePin(index);
            host.toast(pinned
                    ? "Item fixado no cache local: será guardado por inteiro e não sai por espaço."
                    : "Item solto: volta a poder sair do cache local por espaço.", ToastType.INFO);
        });

        Button remove = Ui.iconButton("trash", "Remover da fila (apaga o arquivo baixado, se houver)",
                "btn", "btn-ghost", "btn-icon", "btn-small", "btn-danger-hover");
        remove.setOnAction(event -> removeFromQueue(video, index));

        // Download do item direto pela fila, com barra e porcentagem ao lado do botão.
        ProgressBar dlBar = new ProgressBar(0);
        dlBar.getStyleClass().add("download-bar");
        dlBar.setPrefWidth(86);
        dlBar.setMinWidth(86);
        dlBar.setMaxWidth(86);
        dlBar.setPrefHeight(6);
        dlBar.setMinHeight(6);
        dlBar.setMaxHeight(6);
        Label dlPercent = new Label();
        dlPercent.getStyleClass().add("download-percent");
        dlPercent.setMinWidth(64);
        HBox dlBox = new HBox(6, dlBar, dlPercent);
        dlBox.setAlignment(Pos.CENTER_LEFT);
        dlBox.setVisible(false);
        dlBox.setManaged(false);
        Button download = Ui.iconButton("download", "Baixar vídeo para tocar offline", "btn", "btn-ghost", "btn-icon", "btn-small");
        download.setOnAction(event -> toggleDownload(video));
        titles.put(video.id, video.title);
        DownloadUi dlUi = new DownloadUi(video, download, dlBox, dlBar, dlPercent);
        downloadUis.put(video.id, dlUi);
        refreshDownload(dlUi);

        // Espaço generoso entre os botões (e um respiro antes de remover) para não
        // clicar no botão errado ao passar o mouse.
        for (Button action : List.of(up, down, edit, pin, preview, show, copyLink, download, remove)) {
            action.getStyleClass().add("queue-action");
        }
        HBox actions = new HBox(10, up, down, edit, pin, preview, show, copyLink, download, dlBox, remove);
        actions.setAlignment(Pos.CENTER_RIGHT);
        HBox.setMargin(remove, new Insets(0, 0, 0, 12));

        row.getChildren().addAll(number, thumb, info, actions);

        // Ao passar o mouse na linha, o vídeo vai para a frente do preparo:
        // quando o operador clica em Prévia ou no show, ele abre quase na hora.
        PauseTransition prefetchDelay = new PauseTransition(Duration.millis(150));
        prefetchDelay.setOnFinished(event -> ctx.playback.hoverPrep(video));
        row.setOnMouseEntered(event -> prefetchDelay.playFromStart());
        row.setOnMouseExited(event -> {
            prefetchDelay.stop();
            if (!Hover.pointerInside(row)) {
                ctx.playback.hoverPrep(null);
            }
        });
        return row;
    }

    // ------------------------------------------------------------ downloads

    /** Remove o item da fila; se ele foi baixado, apaga também o arquivo do computador. */
    private void removeFromQueue(Video video, int index) {
        if (index == ctx.playlist.currentIndex() && ctx.playback.showActiveProperty().get()) {
            ctx.playback.showStop();
        }
        boolean wasDownloading = ctx.downloadService.isDownloading(video.id);
        boolean hadDownload = ctx.downloadStore.isDownloaded(video.id);
        if (wasDownloading) {
            ctx.downloadService.cancel(video.id);
        }
        if (ctx.playlist.remove(index)) {
            if (hadDownload) {
                ctx.downloadStore.remove(video.id, true);
                ctx.streamResolver.invalidate(video.id);
                host.toast("Removido da fila e arquivo baixado apagado.", ToastType.INFO);
            } else if (wasDownloading) {
                host.toast("Removido da fila. Download cancelado.", ToastType.INFO);
            } else {
                host.toast("Removido da fila.", ToastType.INFO);
            }
        }
    }

    /** Botão de download da linha: inicia o download ou cancela o que está em andamento. */
    private void toggleDownload(Video video) {
        if (ctx.downloadService.isDownloading(video.id)) {
            ctx.downloadService.cancel(video.id);
            return;
        }
        if (ctx.downloadStore.isDownloaded(video.id)) {
            return;
        }
        ctx.downloadService.download(video, null);
        DownloadUi ui = downloadUis.get(video.id);
        if (ui != null) {
            refreshDownload(ui);
        }
    }

    private void onDownloadEvent(DownloadProgress progress) {
        for (DownloadUi ui : downloadUis.values()) {
            refreshDownload(ui);
        }
        if (progress == null) {
            return;
        }
        String title = titles.getOrDefault(progress.videoId(), "vídeo");
        switch (progress.stage()) {
            case DONE -> {
                ctx.streamResolver.invalidate(progress.videoId());
                host.toast("Download concluído: " + title + ". Este vídeo agora tocará do arquivo local.",
                        ToastType.SUCCESS);
            }
            case ERROR -> host.toast(progress.message() == null || progress.message().isBlank()
                    ? "Falha no download de " + title : progress.message(), ToastType.ERROR);
            case CANCELLED -> host.toast("Download cancelado: " + title, ToastType.INFO);
            default -> {
            }
        }
    }

    /** Ajusta botão, barra e porcentagem de uma linha conforme o estado do download. */
    private void refreshDownload(DownloadUi ui) {
        String id = ui.video.id;
        DownloadProgress p = ctx.downloadService.progressOf(id);
        boolean downloaded = ctx.downloadStore.isDownloaded(id);
        ui.button.getStyleClass().removeAll("downloading", "downloaded");
        ui.button.setDisable(false);
        if (p != null) {
            ui.button.getStyleClass().add("downloading");
            ui.button.setGraphic(Icons.icon("close", 15, "#FF7A6E"));
            Ui.tooltip(ui.button, "Cancelar download");
            ui.box.setVisible(true);
            ui.box.setManaged(true);
            switch (p.stage()) {
                case PREPARING -> {
                    ui.bar.setProgress(ProgressBar.INDETERMINATE_PROGRESS);
                    ui.percent.setText("Preparando...");
                }
                case MERGING -> {
                    ui.bar.setProgress(1);
                    ui.percent.setText("Finalizando...");
                }
                default -> {
                    int percent = (int) Math.round(p.percent());
                    String label = p.message() == null || p.message().isBlank()
                            ? (percent < 0 ? "…" : percent + "%") : p.message();
                    ui.bar.setProgress(percent < 0 ? ProgressBar.INDETERMINATE_PROGRESS
                            : Math.max(0, Math.min(1, p.percent() / 100.0)));
                    ui.percent.setText(label);
                }
            }
            String tip = "Baixando " + ui.percent.getText();
            if (p.speed() != null && !p.speed().isBlank()) {
                tip += " · " + p.speed();
            }
            if (p.eta() != null && !p.eta().isBlank()) {
                tip += " · restam " + p.eta();
            }
            tip += " · clique para cancelar";
            Ui.tooltip(ui.button, tip);
        } else if (downloaded) {
            ui.button.getStyleClass().add("downloaded");
            ui.button.setGraphic(Icons.icon("check", 15, "#5BE49B"));
            ui.button.setDisable(true);
            Ui.tooltip(ui.button, "Baixado — toca do arquivo local. Remover da fila apaga o arquivo.");
            ui.box.setVisible(false);
            ui.box.setManaged(false);
        } else {
            ui.button.setGraphic(Icons.icon("download", 15, Ui.SOFT));
            Ui.tooltip(ui.button, "Baixar vídeo para tocar offline");
            ui.box.setVisible(false);
            ui.box.setManaged(false);
        }
    }

    // ------------------------------------------------------- link do YouTube

    private void openLinkDialog() {
        VBox root = new VBox(12);
        root.getStyleClass().add("dialog-root");
        root.setPrefWidth(580);
        root.setMaxWidth(580);
        root.setMaxHeight(javafx.scene.layout.Region.USE_PREF_SIZE);

        StackPane iconBox = new StackPane(Icons.icon("plus", 18, "#FF8B7E"));
        iconBox.getStyleClass().add("feature-icon");
        iconBox.setMinSize(38, 38);
        iconBox.setPrefSize(38, 38);
        iconBox.setMaxSize(38, 38);
        Label title = new Label("Adicionar vídeo à fila");
        title.getStyleClass().add("dialog-title");
        Label subtitle = new Label("Cole um link do YouTube (a miniatura e os dados vêm automaticamente) ou escolha "
                + "um arquivo de vídeo do computador para tocar direto do disco.");
        subtitle.getStyleClass().add("dialog-subtitle");
        subtitle.setWrapText(true);
        VBox heading = new VBox(3, title, subtitle);
        HBox.setHgrow(heading, Priority.ALWAYS);
        Button close = Ui.iconButton("close", "Fechar", "btn", "btn-ghost", "btn-icon", "btn-tiny");
        close.setOnAction(event -> host.hideModal());
        HBox header = new HBox(10, iconBox, heading, close);
        header.setAlignment(Pos.TOP_LEFT);

        Label linkLabel = new Label("LINK DO VÍDEO");
        linkLabel.getStyleClass().add("field-label");
        TextField linkField = new TextField();
        linkField.getStyleClass().add("dialog-field");
        linkField.setPromptText("https://www.youtube.com/watch?v=...  ou  https://youtu.be/...");

        Label titleLabel = new Label("TÍTULO DO ITEM NA FILA (OPCIONAL)");
        titleLabel.getStyleClass().add("field-label");
        TextField titleField = new TextField();
        titleField.getStyleClass().add("dialog-field");
        titleField.setPromptText("Ex.: Louvor especial: Adriana, Provia e Verde");

        Label hint = new Label("Sem título, aparece o nome do vídeo no YouTube. Com título, o nome original continua "
                + "visível abaixo do item na fila.");
        hint.getStyleClass().add("field-hint");
        hint.setWrapText(true);

        Label error = new Label();
        error.getStyleClass().add("dialog-error");
        error.setWrapText(true);
        error.setVisible(false);
        error.setManaged(false);

        Button add = Ui.button("Adicionar à fila", "plus", "btn", "btn-primary");

        // Alternativa ao link: escolher um arquivo de vídeo do computador.
        Label orLabel = new Label("OU ESCOLHA UM ARQUIVO DO COMPUTADOR");
        orLabel.getStyleClass().add("field-label");
        Button choose = Ui.button("Escolher arquivo do computador...", "folder", "btn", "btn-soft", "btn-compact");
        Ui.tooltip(choose, "Selecionar um vídeo (mp4, mkv, mov, webm...) salvo no computador");
        Label chosenLabel = new Label();
        chosenLabel.getStyleClass().add("field-hint");
        chosenLabel.setWrapText(true);
        chosenLabel.setVisible(false);
        chosenLabel.setManaged(false);
        VBox fileBox = new VBox(6, orLabel, choose, chosenLabel);
        fileBox.setAlignment(Pos.CENTER_LEFT);
        java.io.File[] chosenFile = new java.io.File[1];

        choose.setOnAction(event -> {
            FileChooser chooser = new FileChooser();
            chooser.setTitle("Escolher vídeo do computador");
            chooser.getExtensionFilters().addAll(
                    new FileChooser.ExtensionFilter("Vídeos",
                            "*.mp4", "*.m4v", "*.mkv", "*.mov", "*.webm", "*.avi", "*.wmv", "*.flv", "*.mpg",
                            "*.mpeg", "*.ts", "*.3gp"),
                    new FileChooser.ExtensionFilter("Todos os arquivos", "*.*"));
            try {
                java.io.File dir = ctx.paths.downloadsDir().toFile();
                if (dir.isDirectory()) {
                    chooser.setInitialDirectory(dir);
                }
            } catch (RuntimeException ignored) {
                // diretório inicial é opcional
            }
            java.io.File picked = chooser.showOpenDialog(host.stage());
            if (picked != null) {
                chosenFile[0] = picked;
                chosenLabel.setText("Arquivo selecionado: " + picked.getName());
                chosenLabel.setVisible(true);
                chosenLabel.setManaged(true);
                linkField.clear();
                error.setVisible(false);
                error.setManaged(false);
                add.setText("Adicionar arquivo à fila");
            }
        });
        linkField.textProperty().addListener((obs, old, value) -> {
            if (value != null && !value.isBlank() && chosenFile[0] != null) {
                chosenFile[0] = null;
                chosenLabel.setVisible(false);
                chosenLabel.setManaged(false);
                add.setText("Adicionar à fila");
            }
        });

        Button cancel = Ui.button("Cancelar", null, "btn", "btn-ghost");
        cancel.setOnAction(event -> host.hideModal());
        HBox actions = new HBox(10, Ui.hspacer(), cancel, add);
        actions.setAlignment(Pos.CENTER_RIGHT);
        actions.getStyleClass().add("dialog-actions");

        Runnable submit = () -> {
            String customTitle = titleField.getText() == null ? "" : titleField.getText().trim();
            if (chosenFile[0] != null) {
                addLocalFile(chosenFile[0], customTitle, error);
                return;
            }
            Optional<String> parsed = YouTubeLinks.extractVideoId(linkField.getText());
            if (parsed.isEmpty()) {
                showDialogError(error, "Cole um link válido do YouTube (ex.: https://youtu.be/...).");
                linkField.requestFocus();
                return;
            }
            String videoId = parsed.get();
            if (ctx.playlist.contains(videoId)) {
                showDialogError(error, "Este vídeo já está na fila.");
                return;
            }
            error.setVisible(false);
            error.setManaged(false);
            linkField.setDisable(true);
            titleField.setDisable(true);
            cancel.setDisable(true);
            add.setDisable(true);
            ProgressIndicator spinner = new ProgressIndicator();
            spinner.setPrefSize(15, 15);
            spinner.setMaxSize(15, 15);
            spinner.getStyleClass().add("button-spinner");
            add.setText("Buscando vídeo...");
            add.setGraphic(spinner);

            Thread.ofVirtual().name("palco-link").start(() -> {
                Video fetched = YouTubeMetadata.fetch(ctx.ytDlp, ctx.mapper, videoId);
                fetched.label = customTitle;
                Platform.runLater(() -> {
                    boolean added = ctx.playlist.add(fetched);
                    host.hideModal();
                    if (added) {
                        ctx.thumbnails.load(fetched, image -> { });
                        ctx.sourceBroker.prefetch(fetched);
                        host.toast("Adicionado à fila: " + fetched.displayTitle(), ToastType.INFO);
                    } else {
                        host.toast("Este vídeo já está na fila.", ToastType.INFO);
                    }
                });
            });
        };

        linkField.setOnAction(event -> submit.run());
        titleField.setOnAction(event -> submit.run());
        add.setOnAction(event -> submit.run());

        root.getChildren().addAll(header, linkLabel, linkField, titleLabel, titleField, hint, fileBox, error, actions);
        host.showModal(root);
        Platform.runLater(linkField::requestFocus);
    }

    /** Adiciona à fila um arquivo de vídeo do computador (toca direto do disco). */
    private void addLocalFile(java.io.File file, String customTitle, Label error) {
        if (file == null || !file.isFile()) {
            showDialogError(error, "Arquivo não encontrado. Escolha outro arquivo.");
            return;
        }
        String path = file.getAbsolutePath();
        String id = "local:" + path.toLowerCase(Locale.ROOT);
        if (ctx.playlist.contains(id)) {
            showDialogError(error, "Este arquivo já está na fila.");
            return;
        }
        Video video = new Video();
        video.id = id;
        String name = file.getName();
        int dot = name.lastIndexOf('.');
        video.title = dot > 0 ? name.substring(0, dot) : name;
        video.channel = "Arquivo do computador";
        video.url = "";
        video.thumbnailUrl = "";
        video.localPath = path;
        video.durationSeconds = -1;
        video.label = customTitle;
        boolean added = ctx.playlist.add(video);
        host.hideModal();
        if (added) {
            host.toast("Adicionado à fila: " + video.displayTitle(), ToastType.INFO);
        } else {
            host.toast("Este arquivo já está na fila.", ToastType.INFO);
        }
    }

    // --------------------------------------------------- título personalizado

    private void openTitleDialog(Video video) {
        if (video == null) {
            return;
        }
        VBox root = new VBox(12);
        root.getStyleClass().add("dialog-root");
        root.setPrefWidth(560);
        root.setMaxWidth(560);
        root.setMaxHeight(javafx.scene.layout.Region.USE_PREF_SIZE);

        StackPane iconBox = new StackPane(Icons.icon("edit", 18, "#FF8B7E"));
        iconBox.getStyleClass().add("feature-icon");
        iconBox.setMinSize(38, 38);
        iconBox.setPrefSize(38, 38);
        iconBox.setMaxSize(38, 38);
        Label title = new Label("Título do item na fila");
        title.getStyleClass().add("dialog-title");
        Label subtitle = new Label("Dê um nome ao item como o operador quer anunciar. O nome original do vídeo "
                + "continua visível abaixo.");
        subtitle.getStyleClass().add("dialog-subtitle");
        subtitle.setWrapText(true);
        VBox heading = new VBox(3, title, subtitle);
        HBox.setHgrow(heading, Priority.ALWAYS);
        Button close = Ui.iconButton("close", "Fechar", "btn", "btn-ghost", "btn-icon", "btn-tiny");
        close.setOnAction(event -> host.hideModal());
        HBox header = new HBox(10, iconBox, heading, close);
        header.setAlignment(Pos.TOP_LEFT);

        Label fieldLabel = new Label("TÍTULO PERSONALIZADO");
        fieldLabel.getStyleClass().add("field-label");
        TextField field = new TextField(video.hasCustomLabel() ? video.label : "");
        field.getStyleClass().add("dialog-field");
        field.setPromptText(video.title);

        Label hint = new Label("Ex.: Louvor especial: Adriana, Provia e Verde. Deixe em branco para usar o nome original "
                + "do vídeo.");
        hint.getStyleClass().add("field-hint");
        hint.setWrapText(true);

        Button clear = Ui.button("Usar nome original", null, "btn", "btn-ghost");
        clear.setOnAction(event -> field.clear());
        Button cancel = Ui.button("Cancelar", null, "btn", "btn-ghost");
        cancel.setOnAction(event -> host.hideModal());
        Button save = Ui.button("Salvar título", "check", "btn", "btn-primary");

        Runnable submit = () -> {
            String text = field.getText() == null ? "" : field.getText().trim();
            int index = ctx.playlist.indexOf(video.id);
            if (index >= 0) {
                ctx.playlist.setLabel(index, text);
            }
            host.hideModal();
            host.toast(text.isBlank() ? "Nome original restaurado." : "Título atualizado: " + text, ToastType.INFO);
        };
        field.setOnAction(event -> submit.run());
        save.setOnAction(event -> submit.run());

        HBox actions = new HBox(10, clear, Ui.hspacer(), cancel, save);
        actions.setAlignment(Pos.CENTER_LEFT);
        actions.getStyleClass().add("dialog-actions");

        root.getChildren().addAll(header, fieldLabel, field, hint, actions);
        host.showModal(root);
        Platform.runLater(field::requestFocus);
    }

    private static void showDialogError(Label error, String message) {
        error.setText(message);
        error.setVisible(true);
        error.setManaged(true);
    }

    private static void showImage(ImageView view, Image image) {
        if (image != null && !image.isError()) {
            view.setImage(image);
            view.setVisible(true);
        }
    }

    private static Label tag(String text, String styleClass) {
        Label label = new Label(text);
        label.getStyleClass().addAll("row-tag", styleClass);
        return label;
    }

    private VBox buildEmptyState() {
        VBox box = new VBox(12);
        box.setAlignment(Pos.CENTER);
        box.setPadding(new Insets(30, 20, 30, 20));
        StackPane iconCircle = new StackPane(Icons.icon("queue", 30, "#FF6A5C"));
        iconCircle.getStyleClass().add("empty-icon");
        iconCircle.setMinSize(78, 78);
        iconCircle.setPrefSize(78, 78);
        iconCircle.setMaxSize(78, 78);
        Label title = new Label("Sua fila está vazia");
        title.getStyleClass().add("empty-title");
        title.setStyle("-fx-font-size: 21px;");
        Label subtitle = new Label("Adicione vídeos pela busca, por link do YouTube ou por arquivo do computador em “Adicionar vídeo”. "
                + "Você também pode dar um título próprio a cada item da fila.");
        subtitle.getStyleClass().add("empty-subtitle");
        subtitle.setWrapText(true);
        subtitle.setMaxWidth(540);
        subtitle.setTextAlignment(javafx.scene.text.TextAlignment.CENTER);
        Button go = Ui.button("Ir para a busca", "search", "btn", "btn-primary");
        go.setOnAction(event -> host.navigate("search"));
        Button addLink = Ui.button("Adicionar vídeo", "plus", "btn", "btn-soft");
        addLink.setOnAction(event -> openLinkDialog());
        HBox buttons = new HBox(10, go, addLink);
        buttons.setAlignment(Pos.CENTER);
        box.getChildren().addAll(iconCircle, title, subtitle, buttons);
        return box;
    }

    private static Label wrapLabel(String text, String styleClass) {
        Label label = new Label(text);
        label.getStyleClass().add(styleClass);
        label.setWrapText(true);
        HBox.setHgrow(label, Priority.ALWAYS);
        label.setMaxWidth(Double.MAX_VALUE);
        return label;
    }

    private static String totalDuration(long seconds) {
        long hours = seconds / 3600;
        long minutes = (seconds % 3600) / 60;
        if (hours > 0) {
            return hours + " h " + minutes + " min";
        }
        return Math.max(1, minutes) + " min";
    }
}
