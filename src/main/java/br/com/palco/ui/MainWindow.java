package br.com.palco.ui;

import br.com.palco.AppContext;
import br.com.palco.core.AppSettings;
import br.com.palco.core.AppInfo;
import br.com.palco.media.ShowWindow;
import javafx.animation.FadeTransition;
import javafx.animation.PauseTransition;
import javafx.application.Platform;
import javafx.beans.binding.Bindings;
import javafx.beans.binding.BooleanBinding;
import javafx.beans.binding.StringBinding;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Cursor;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.Hyperlink;
import javafx.scene.control.Label;
import javafx.scene.control.Tooltip;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.scene.text.TextAlignment;
import javafx.stage.Stage;
import javafx.util.Duration;

import java.awt.Desktop;
import java.net.URI;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Janela do operador: barra lateral de navegação, cabeçalho contextual,
 * pilha de visualizações e camada de notificações.
 */
public final class MainWindow {
    private final AppContext ctx;
    private final Stage stage;
    private final StackPane root = new StackPane();
    private final StackPane contentHost = new StackPane();
    private final StackPane modalLayer = new StackPane();
    private final VBox toastLayer = new VBox(10);
    private final ShowWindow showWindow;

    private final SearchView searchView;
    private final PreviewModal previewModal;
    private final PlayerView playerView;
    // Fila e Administração são construídas só quando o operador abre essas telas:
    // a janela aparece mais rápido e o app usa menos memória no início.
    private QueueView queueView;
    private AdminView adminView;
    private final Map<String, Node> views = new LinkedHashMap<>();
    private final Map<String, NavItem> navItems = new LinkedHashMap<>();

    private final Label headerTitle = new Label();
    private final Label headerSubtitle = new Label();
    private final Label showPillLabel = new Label("Show fechado");
    private final Region showPillDot = new Region();

    private final HBox warningBanner = new HBox(10);
    private final Label warningLabel = new Label();

    private String currentKey = "search";
    private boolean playbackAttached;

    public MainWindow(AppContext ctx, Stage stage) {
        this.ctx = ctx;
        this.stage = stage;
        this.showWindow = new ShowWindow();

        root.getStyleClass().add("root");

        BorderPane shell = new BorderPane();
        shell.getStyleClass().add("shell");
        shell.setLeft(buildSidebar());

        VBox center = new VBox();
        center.getStyleClass().add("content-area");
        center.getChildren().addAll(buildHeader(), buildWarningBanner(), contentHost);
        VBox.setVgrow(contentHost, Priority.ALWAYS);
        contentHost.setMinHeight(0);
        shell.setCenter(center);

        root.getChildren().add(shell);

        // Camada de diálogos (sobreposição dentro da própria janela): mantém a
        // janela maximizada e evita janelas extras do sistema.
        modalLayer.getStyleClass().add("modal-backdrop");
        modalLayer.setVisible(false);
        modalLayer.setManaged(false);
        modalLayer.setPadding(new Insets(28));
        modalLayer.setOnMouseClicked(event -> {
            if (event.getTarget() == modalLayer) {
                hideModal();
            }
        });
        root.getChildren().add(modalLayer);
        root.addEventFilter(javafx.scene.input.KeyEvent.KEY_PRESSED, event -> {
            if (event.getCode() != javafx.scene.input.KeyCode.ESCAPE) {
                return;
            }
            if (modalLayer.isVisible()) {
                hideModal();
                event.consume();
            } else if (ctx.playback.showFailureShowing()) {
                // Aviso de falha no telão (Fase D): o ESC na tela do operador
                // fecha o telão, como o "Encerrar show" (o foco do teclado pode
                // estar aqui, não na tela do show).
                ctx.playback.dismissShowFailure();
                event.consume();
            } else if ("player".equals(currentKey) && ctx.playback.showActiveProperty().get()) {
                // Na aba "Ao vivo", ESC encerra o show — o mesmo que o botão
                // "Encerrar show" (e o ESC na própria tela do show).
                ctx.playback.showStop();
                event.consume();
            }
        });

        // As views são criadas depois do shell para que cabeçalho e cartões de
        // status já existam quando elas dispararem atualizações.
        searchView = new SearchView(ctx, this);
        previewModal = new PreviewModal(ctx, this);
        playerView = new PlayerView(ctx, this);

        registerView("search", searchView);
        registerView("player", playerView);

        toastLayer.setAlignment(Pos.TOP_RIGHT);
        toastLayer.setPadding(new Insets(18, 22, 0, 0));
        toastLayer.setSpacing(10);
        toastLayer.setMouseTransparent(true);
        toastLayer.setPickOnBounds(false);
        StackPane.setAlignment(toastLayer, Pos.TOP_RIGHT);
        root.getChildren().add(toastLayer);

        ctx.playback.setOnError(message -> toast(message, ToastType.ERROR));
        ctx.playback.setOnInfo(message -> toast(message, ToastType.INFO));
        // O plugin do navegador altera a fila por fora da janela: avisa o operador.
        ctx.apiServer.setNotifier(message -> toast(message, ToastType.INFO));
        ctx.playback.showActiveProperty().addListener((obs, old, active) -> {
            updateShowPill();
            if (Boolean.TRUE.equals(active)) {
                refocusOperator();
            }
        });
        ctx.playback.showLoadingProperty().addListener((obs, old, loading) -> {
            updateShowPill();
            if (Boolean.TRUE.equals(loading)) {
                refocusOperator();
            }
        });

        updateShowPill();

        navigate("search");
    }

    /**
     * Cria os players VLC sobre as superfícies JavaFX: prévia do operador,
     * espelho do show (tela Ao vivo) e tela do show em fullscreen. Fica fora
     * do construtor para o splash mostrar "Carregando o player de vídeo (VLC)…"
     * e deixar a barra de progresso andar entre as etapas do carregamento.
     * Deve ser chamado uma vez, na thread do JavaFX.
     */
    public void attachPlayback() {
        if (playbackAttached) {
            return;
        }
        playbackAttached = true;
        ctx.playback.attach(previewModal.imageView(), playerView.mirrorImageView(), showWindow);
        if (!ctx.playback.engineAvailable()) {
            showVlcWarning(ctx.playback.engineError());
        }
    }

    public StackPane getRoot() {
        return root;
    }

    public ShowWindow showWindow() {
        return showWindow;
    }

    /** Abre um diálogo centralizado sobre a janela do operador. */
    public void showModal(Node card) {
        modalLayer.getChildren().setAll(card);
        modalLayer.setVisible(true);
        modalLayer.setManaged(true);
        modalLayer.setOpacity(0);
        FadeTransition fade = new FadeTransition(Duration.millis(140), modalLayer);
        fade.setToValue(1);
        fade.play();
    }

    /** Abre a prévia do operador em modal suspenso. */
    public void showPreviewModal() {
        showModal(previewModal);
    }

    /** Fecha o diálogo aberto, se houver. */
    public void hideModal() {
        if (previewModal != null && modalLayer.getChildren().contains(previewModal)) {
            previewModal.onClosed();
        }
        modalLayer.setVisible(false);
        modalLayer.setManaged(false);
        modalLayer.getChildren().clear();
    }

    // ------------------------------------------------------------ barra lateral

    private VBox buildSidebar() {
        VBox sidebar = new VBox();
        sidebar.getStyleClass().add("sidebar");
        sidebar.setPrefWidth(224);
        sidebar.setMinWidth(224);
        sidebar.setMaxWidth(224);
        sidebar.setPadding(new Insets(22, 14, 16, 14));
        sidebar.setSpacing(6);

        ImageView logo = new ImageView(new Image(getClass().getResourceAsStream("/br/com/palco/ui/icon.png")));
        logo.setFitWidth(42);
        logo.setFitHeight(42);
        logo.setPreserveRatio(true);
        logo.setSmooth(true);
        Label brandName = new Label("palco");
        brandName.getStyleClass().add("brand-name");
        Label brandTag = new Label("STUDIO");
        brandTag.getStyleClass().add("brand-tag");
        VBox brandText = new VBox(-2, brandName, brandTag);
        brandText.setAlignment(Pos.CENTER_LEFT);
        HBox brand = new HBox(10, logo, brandText);
        brand.setAlignment(Pos.CENTER_LEFT);
        brand.getStyleClass().add("brand");
        VBox.setMargin(brand, new Insets(0, 0, 20, 4));

        Label sectionLabel = new Label("OPERAÇÃO");
        sectionLabel.getStyleClass().add("sidebar-section");
        VBox.setMargin(sectionLabel, new Insets(0, 0, 6, 8));

        BooleanBinding hasItems = Bindings.createBooleanBinding(() -> !ctx.playlist.items().isEmpty(), ctx.playlist.items());
        StringBinding queueBadgeText = Bindings.createStringBinding(() -> String.valueOf(ctx.playlist.items().size()), ctx.playlist.items());
        Label queueBadge = new Label();
        queueBadge.textProperty().bind(queueBadgeText);
        queueBadge.getStyleClass().add("nav-badge");
        queueBadge.visibleProperty().bind(hasItems);
        queueBadge.managedProperty().bind(hasItems);

        NavItem search = navItem("search", "search", "Buscar", null);
        NavItem queue = navItem("queue", "queue", "Fila", queueBadge);
        NavItem player = navItem("player", "cast", "Ao vivo", null);
        NavItem admin = navItem("admin", "sliders", "Administração", null);

        Region spacer = new Region();
        VBox.setVgrow(spacer, Priority.ALWAYS);

        Hyperlink creditsLink = new Hyperlink("Créditos");
        creditsLink.setGraphic(Icons.icon("info", 14, "#8E99B0"));
        creditsLink.setGraphicTextGap(6);
        creditsLink.getStyleClass().add("sidebar-credits-link");
        creditsLink.setMaxWidth(Double.MAX_VALUE);
        creditsLink.setAlignment(Pos.CENTER);
        creditsLink.setOnAction(event -> showCreditsModal());
        Tooltip.install(creditsLink, new Tooltip("Quem criou o Palco Studio e como entrar em contato"));
        VBox.setMargin(creditsLink, new Insets(0, 0, 2, 0));

        Label version = new Label("Palco Studio · v" + AppInfo.VERSION);
        version.getStyleClass().add("sidebar-version");
        version.setMaxWidth(Double.MAX_VALUE);
        version.setAlignment(Pos.CENTER);

        sidebar.getChildren().addAll(brand, sectionLabel, search.button, queue.button, player.button, admin.button,
                spacer, creditsLink, version);
        return sidebar;
    }

    /**
     * Modal de créditos: igreja, autor e contato de quem criou o Palco Studio.
     * O email é clicável (copia o endereço e tenta abrir o programa de email).
     */
    public void showCreditsModal() {
        VBox root = new VBox(14);
        root.getStyleClass().add("dialog-root");
        root.setPrefWidth(450);
        root.setMaxWidth(450);
        root.setMaxHeight(Region.USE_PREF_SIZE);
        root.setAlignment(Pos.TOP_CENTER);

        StackPane logoBox = new StackPane();
        logoBox.getStyleClass().add("credits-logo");
        logoBox.setMinSize(96, 96);
        logoBox.setPrefSize(96, 96);
        logoBox.setMaxSize(96, 96);
        try (java.io.InputStream in = getClass().getResourceAsStream("/br/com/palco/ui/icon.png")) {
            if (in != null) {
                ImageView logo = new ImageView(new Image(in, 92, 92, true, true));
                logo.setFitWidth(92);
                logo.setFitHeight(92);
                logo.setPreserveRatio(true);
                logo.setSmooth(true);
                logoBox.getChildren().add(logo);
            }
        } catch (Exception ignored) {
            // logo é opcional
        }

        Label name = new Label(AppInfo.NAME);
        name.getStyleClass().add("credits-name");
        Label tagline = new Label(AppInfo.TAGLINE);
        tagline.getStyleClass().add("dialog-subtitle");
        VBox heading = new VBox(4, logoBox, name, tagline);
        heading.setAlignment(Pos.CENTER);
        VBox.setMargin(name, new Insets(6, 0, 0, 0));

        Label orgTitle = new Label("IGREJA");
        orgTitle.getStyleClass().add("field-label");
        Label org = new Label(AppInfo.ORGANIZATION);
        org.getStyleClass().add("credits-org");
        org.setWrapText(true);
        org.setMaxWidth(Double.MAX_VALUE);
        org.setAlignment(Pos.CENTER);
        org.setTextAlignment(TextAlignment.CENTER);
        VBox orgBox = new VBox(4, orgTitle, org);
        orgBox.setAlignment(Pos.CENTER);

        GridPane grid = new GridPane();
        grid.setHgap(12);
        grid.setVgap(9);
        grid.setAlignment(Pos.CENTER);
        grid.getStyleClass().add("credits-grid");

        Label authorKey = new Label("Autor");
        authorKey.getStyleClass().add("credits-key");
        Label authorValue = new Label(AppInfo.AUTHOR);
        authorValue.getStyleClass().add("credits-value");
        grid.add(authorKey, 0, 0);
        grid.add(authorValue, 1, 0);

        Label emailKey = new Label("Email");
        emailKey.getStyleClass().add("credits-key");
        Hyperlink email = new Hyperlink(AppInfo.AUTHOR_EMAIL);
        email.getStyleClass().add("credits-email");
        email.setOnAction(event -> {
            Ui.copyToClipboard(AppInfo.AUTHOR_EMAIL);
            toast("Email copiado: " + AppInfo.AUTHOR_EMAIL, ToastType.INFO);
            try {
                if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.MAIL)) {
                    Desktop.getDesktop().mail(new URI("mailto:" + AppInfo.AUTHOR_EMAIL));
                }
            } catch (Exception ignored) {
                // sem programa de email: o endereço já foi copiado
            }
        });
        Tooltip.install(email, new Tooltip("Copiar o email e abrir o programa de email"));
        grid.add(emailKey, 0, 1);
        grid.add(email, 1, 1);

        Label versionKey = new Label("Versão");
        versionKey.getStyleClass().add("credits-key");
        Label versionValue = new Label(AppInfo.VERSION);
        versionValue.getStyleClass().add("credits-value");
        grid.add(versionKey, 0, 2);
        grid.add(versionValue, 1, 2);

        Button close = Ui.button("Fechar", null, "btn", "btn-primary");
        close.setOnAction(event -> hideModal());
        HBox actions = new HBox(close);
        actions.setAlignment(Pos.CENTER);
        actions.getStyleClass().add("dialog-actions");

        root.getChildren().addAll(heading, orgBox, grid, actions);
        showModal(root);
    }

    private NavItem navItem(String key, String iconName, String title, Node trailing) {
        StackPane iconHolder = new StackPane();
        iconHolder.setMinSize(20, 20);
        iconHolder.setPrefSize(20, 20);
        iconHolder.setMaxSize(20, 20);
        iconHolder.setAlignment(Pos.CENTER_LEFT);
        Label titleLabel = new Label(title);
        titleLabel.getStyleClass().add("nav-label");
        HBox box = new HBox(11, iconHolder, titleLabel);
        box.setAlignment(Pos.CENTER_LEFT);
        if (trailing != null) {
            box.getChildren().addAll(Ui.hspacer(), trailing);
        }
        Button button = new Button();
        button.setGraphic(box);
        button.setMaxWidth(Double.MAX_VALUE);
        button.setAlignment(Pos.CENTER_LEFT);
        button.getStyleClass().add("nav-button");
        button.setOnAction(event -> navigate(key));
        box.prefWidthProperty().bind(button.widthProperty().subtract(28));
        NavItem item = new NavItem(key, iconName, title, button, iconHolder);
        navItems.put(key, item);
        return item;
    }

    private final class NavItem {
        final String key;
        final String iconName;
        final String title;
        final Button button;
        final StackPane iconHolder;

        NavItem(String key, String iconName, String title, Button button, StackPane iconHolder) {
            this.key = key;
            this.iconName = iconName;
            this.title = title;
            this.button = button;
            this.iconHolder = iconHolder;
        }

        void setSelected(boolean selected) {
            button.getStyleClass().remove("selected");
            if (selected) {
                button.getStyleClass().add("selected");
            }
            iconHolder.getChildren().setAll(Icons.icon(iconName, 18, selected ? "#FF8B7E" : "#98A1B7"));
        }
    }

    // ------------------------------------------------------------ cabeçalho

    private HBox buildHeader() {
        headerTitle.getStyleClass().add("page-title");
        headerSubtitle.getStyleClass().add("page-subtitle");

        VBox titles = new VBox(2, headerTitle, headerSubtitle);
        titles.setAlignment(Pos.CENTER_LEFT);

        showPillDot.getStyleClass().addAll("status-dot", "off");
        showPillDot.setMinSize(8, 8);
        showPillDot.setPrefSize(8, 8);
        showPillDot.setMaxSize(8, 8);
        showPillLabel.getStyleClass().add("status-pill-label");
        HBox showPill = new HBox(7, showPillDot, showPillLabel);
        showPill.getStyleClass().addAll("status-pill", "top-pill");
        showPill.setAlignment(Pos.CENTER_LEFT);
        showPill.setCursor(Cursor.HAND);
        showPill.setOnMouseClicked(event -> navigate("player"));
        Tooltip.install(showPill, new Tooltip("Abrir o controle da tela do show"));

        HBox header = new HBox(10, titles, Ui.hspacer(), showPill);
        header.setAlignment(Pos.CENTER_LEFT);
        header.getStyleClass().add("header");
        header.setPadding(new Insets(20, 30, 14, 30));
        return header;
    }

    private HBox buildWarningBanner() {
        warningLabel.getStyleClass().add("warning-banner-text");
        warningLabel.setWrapText(true);
        Button action = Ui.button("Ver administração", "sliders", "btn", "btn-ghost", "btn-compact");
        action.setOnAction(event -> navigate("admin"));
        warningBanner.getChildren().addAll(Icons.icon("warning", 18, "#FFC46B"), warningLabel, Ui.hspacer(), action);
        warningBanner.setAlignment(Pos.CENTER_LEFT);
        warningBanner.getStyleClass().add("warning-banner");
        warningBanner.setPadding(new Insets(10, 16, 10, 16));
        VBox.setMargin(warningBanner, new Insets(0, 30, 4, 30));
        warningBanner.setVisible(false);
        warningBanner.setManaged(false);
        return warningBanner;
    }

    private void showVlcWarning(String message) {
        warningLabel.setText("Player de vídeo indisponível: " + (message == null || message.isBlank() ? "player não inicializado." : message));
        warningBanner.setVisible(true);
        warningBanner.setManaged(true);
    }

    // ------------------------------------------------------------ navegação

    /** View da fila (criada na primeira abertura). */
    private QueueView queueView() {
        if (queueView == null) {
            queueView = new QueueView(ctx, this);
        }
        return queueView;
    }

    /** View de Administração (criada na primeira abertura). */
    private AdminView adminView() {
        if (adminView == null) {
            adminView = new AdminView(ctx, this);
        }
        return adminView;
    }

    private void registerView(String key, Node view) {
        views.put(key, view);
        contentHost.getChildren().add(view);
        view.setVisible(false);
        view.setManaged(false);
    }

    public void navigate(String key) {
        Node target = views.get(key);
        if (target == null) {
            // Views preguiçosas: criadas na primeira vez que são abertas.
            if ("queue".equals(key)) {
                target = queueView();
                registerView(key, target);
            } else if ("admin".equals(key)) {
                target = adminView();
                registerView(key, target);
            }
        }
        if (target == null) {
            return;
        }
        currentKey = key;
        // O espelho do show (segundo player) só roda com a tela "Ao vivo" aberta.
        ctx.playback.setMirrorVisible("player".equals(key));
        for (Map.Entry<String, Node> entry : views.entrySet()) {
            boolean active = entry.getKey().equals(key);
            entry.getValue().setVisible(active);
            entry.getValue().setManaged(active);
        }
        for (NavItem item : navItems.values()) {
            item.setSelected(item.key.equals(key));
        }
        switch (key) {
            case "search" -> {
                headerTitle.setText("Buscar vídeos");
                headerSubtitle.setText("Pesquise no YouTube, confira na prévia, monte a fila ou toque no show");
                searchView.onShown();
            }
            case "queue" -> {
                headerTitle.setText("Fila");
                headerSubtitle.setText("Monte a sequência da programação e envie cada vídeo para a tela do show");
                queueView().onShown();
            }
            case "player" -> {
                headerTitle.setText("Ao vivo");
                headerSubtitle.setText("O que está sendo reproduzido na tela do show e os controles do telão");
                playerView.onShown();
            }
            case "admin" -> {
                headerTitle.setText("Administração");
                headerSubtitle.setText("Telas, comportamento do show, qualidade e dependências");
                adminView().onShown();
            }
            default -> {
            }
        }
    }

    public String currentKey() {
        return currentKey;
    }

    /**
     * Traz a janela do operador de volta para a frente/foco depois que a tela do show abre.
     * Sem isso, o primeiro clique na janela do operador (ex.: no botão de prévia da fila) só
     * servia para ativar a janela e o botão parecia precisar de dois cliques.
     */
    private void refocusOperator() {
        AppSettings settings = ctx.settings();
        if (settings != null && settings.operatorScreen == settings.showScreen) {
            // Operador e show no mesmo monitor: o telão fica na frente (para
            // operar, o operador alterna com Alt+Tab). Trazer a janela do
            // operador para a frente aqui esconderia o show que acabou de abrir.
            return;
        }
        for (long delay : new long[]{120, 500, 1300}) {
            PauseTransition pause = new PauseTransition(Duration.millis(delay));
            pause.setOnFinished(event -> {
                if (stage != null && stage.isShowing() && ctx.playback.showActiveProperty().get()) {
                    if (stage.isIconified()) {
                        stage.setIconified(false);
                    }
                    stage.toFront();
                    stage.requestFocus();
                }
            });
            pause.play();
        }
    }

    // ------------------------------------------------------------ status e toasts


    private void updateShowPill() {
        if (!Platform.isFxApplicationThread()) {
            Platform.runLater(this::updateShowPill);
            return;
        }
        boolean active = ctx.playback.showActiveProperty().get();
        boolean loading = ctx.playback.showLoadingProperty().get();
        showPillDot.getStyleClass().removeAll("on", "off", "loading", "live");
        if (active && loading) {
            showPillLabel.setText("Preparando show...");
            showPillDot.getStyleClass().add("loading");
        } else if (active) {
            showPillLabel.setText("Show ao vivo");
            showPillDot.getStyleClass().addAll("on", "live");
        } else {
            showPillLabel.setText("Show fechado");
            showPillDot.getStyleClass().add("off");
        }
    }

    public void toast(String message, ToastType type) {
        if (!Platform.isFxApplicationThread()) {
            Platform.runLater(() -> toast(message, type));
            return;
        }
        if (message == null || message.isBlank()) {
            return;
        }
        ToastType effective = type == null ? ToastType.INFO : type;
        String iconName = switch (effective) {
            case SUCCESS -> "check";
            case ERROR -> "warning";
            case INFO -> "info";
        };
        String color = switch (effective) {
            case SUCCESS -> "#7DE2A9";
            case ERROR -> "#FF8B7E";
            case INFO -> "#9DB7FF";
        };
        Label text = new Label(message);
        text.getStyleClass().add("toast-text");
        text.setWrapText(true);
        text.setMaxWidth(360);
        HBox toast = new HBox(10, Icons.icon(iconName, 17, color), text);
        toast.setAlignment(Pos.CENTER_LEFT);
        toast.getStyleClass().addAll("toast", effective.styleClass());
        toast.setMaxWidth(430);
        toast.setMouseTransparent(true);

        toastLayer.getChildren().add(toast);
        while (toastLayer.getChildren().size() > 4) {
            toastLayer.getChildren().remove(0);
        }
        toast.setOpacity(0);
        FadeTransition in = new FadeTransition(Duration.millis(160), toast);
        in.setFromValue(0);
        in.setToValue(1);
        PauseTransition hold = new PauseTransition(Duration.millis(effective == ToastType.ERROR ? 7000 : 4200));
        FadeTransition out = new FadeTransition(Duration.millis(260), toast);
        out.setFromValue(1);
        out.setToValue(0);
        out.setOnFinished(event -> toastLayer.getChildren().remove(toast));
        hold.setOnFinished(event -> out.play());
        in.setOnFinished(event -> hold.play());
        in.play();
    }

    public void openPath(Path path) {
        Thread.ofVirtual().name("palco-open-path").start(() -> {
            try {
                if (Desktop.isDesktopSupported()) {
                    Desktop.getDesktop().open(path.toFile());
                } else {
                    toast("Não foi possível abrir a pasta automaticamente neste sistema.", ToastType.ERROR);
                }
            } catch (Exception ex) {
                toast("Não foi possível abrir a pasta: " + ex.getMessage(), ToastType.ERROR);
            }
        });
    }

    public Stage stage() {
        return stage;
    }
}
