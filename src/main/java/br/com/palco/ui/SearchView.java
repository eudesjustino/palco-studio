package br.com.palco.ui;

import br.com.palco.AppContext;
import br.com.palco.domain.SearchOutcome;
import br.com.palco.domain.Video;
import javafx.animation.PauseTransition;
import javafx.application.Platform;
import javafx.collections.ListChangeListener;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ProgressIndicator;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.TextField;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.util.Duration;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Tela principal do operador: pesquisa no YouTube com resultados em lista
 * (miniatura à esquerda, título, canal e ações) e paginação por scroll
 * infinito. A próxima página já é buscada em segundo plano assim que a atual
 * aparece e entra na lista quando o operador chega perto do fim, para ele não
 * precisar esperar o carregamento.
 */
public final class SearchView extends VBox {
    private static final String[] SUGGESTIONS = {
            "louvor", "hino", "adoração", "instrumental", "playback", "corinho"
    };

    private final AppContext ctx;
    private final MainWindow host;
    private final TextField searchField = new TextField();
    private final Button searchButton;
    private final Button clearButton;
    private final StackPane contentStack = new StackPane();
    private final VBox resultsList = new VBox(12);
    private final ScrollPane resultsScroll;
    private final VBox resultsContainer;
    private final Label summaryLabel = new Label();
    private final HBox footer = new HBox(9);
    private final ProgressIndicator footerSpinner = new ProgressIndicator();
    private final Label footerLabel = new Label();
    private final VBox emptyState;
    private final VBox loadingState;
    private final VBox errorState;
    private final Label loadingTitle = new Label("Buscando no YouTube...");
    private final Label loadingSubtitle = new Label("Trazendo os resultados na mesma ordem da pesquisa do YouTube.");
    private final Label errorLabel = new Label();
    private final List<VideoCard> cards = new ArrayList<>();
    private final Set<String> seenIds = new HashSet<>();
    private final AtomicLong generation = new AtomicLong();
    private final PauseTransition bottomCheck = new PauseTransition(Duration.millis(260));
    /** Espera a rolagem parar para recalcular o que está visível no preparo. */
    private final PauseTransition prepDebounce = new PauseTransition(Duration.millis(150));

    /** A partir daqui (fração da rolagem) a próxima página já entra na lista. */
    private static final boolean DEBUG = Boolean.getBoolean("palco.search.debug");
    private static final double NEAR_END = 0.55;
    /** Fim da lista: se a próxima página ainda não chegou, mostra "carregando". */
    private static final double BOTTOM = 0.90;
    /** Quantos cartões logo abaixo da dobra entram no preparo além dos visíveis. */
    private static final int PREP_AHEAD_COUNT = 2;
    /** Teto de cartões visíveis preparados de uma vez (telas muito altas). */
    private static final int PREP_VISIBLE_MAX = 8;

    private String currentQuery = "";
    private int nextPage = 1;
    private int totalLoaded;
    private long lastElapsedMs;
    private boolean hasMore;
    private boolean searching;
    private boolean loadingMore;
    private SearchOutcome prefetched;
    private boolean prefetching;
    private String prefetchError;
    private long lastPrefetchAttempt;

    public SearchView(AppContext ctx, MainWindow host) {
        this.ctx = ctx;
        this.host = host;
        setSpacing(14);
        setPadding(new Insets(22, 30, 16, 30));

        // ------------------------------------------------------------ barra
        HBox searchBar = new HBox(10);
        searchBar.setAlignment(Pos.CENTER_LEFT);
        searchBar.getStyleClass().add("search-bar");
        searchBar.getChildren().add(Icons.icon("search", 20, "#8F98AF"));

        searchField.getStyleClass().add("search-input");
        searchField.setPromptText("Pesquise no YouTube como você faria no site...");
        searchField.setAccessibleText("Pesquisar vídeos no YouTube");
        HBox.setHgrow(searchField, Priority.ALWAYS);
        searchField.setOnAction(event -> startNewSearch());

        clearButton = Ui.iconButton("close", "Limpar busca", "btn", "btn-ghost", "btn-icon", "btn-tiny");
        clearButton.setVisible(false);
        clearButton.setManaged(false);
        searchField.textProperty().addListener((obs, old, value) -> {
            boolean empty = value == null || value.isEmpty();
            clearButton.setVisible(!empty);
            clearButton.setManaged(!empty);
        });
        clearButton.setOnAction(event -> {
            searchField.clear();
            searchField.requestFocus();
        });

        searchButton = Ui.button("Pesquisar", "search", "btn", "btn-primary", "btn-search");
        searchButton.setOnAction(event -> startNewSearch());

        searchBar.getChildren().addAll(searchField, clearButton, searchButton);

        // --------------------------------------------------------- sugestões
        FlowPane chips = new FlowPane(8, 6);
        chips.setAlignment(Pos.CENTER_LEFT);
        Label chipsLabel = new Label("Sugestões");
        chipsLabel.getStyleClass().add("chips-label");
        chips.getChildren().add(chipsLabel);
        for (String suggestion : SUGGESTIONS) {
            Button chip = new Button(suggestion);
            chip.getStyleClass().add("chip");
            chip.setFocusTraversable(false);
            chip.setOnAction(event -> {
                searchField.setText(suggestion);
                searchField.positionCaret(suggestion.length());
                startNewSearch();
            });
            chips.getChildren().add(chip);
        }

        // ------------------------------------------------------------ estados
        emptyState = buildEmptyState();
        loadingState = buildLoadingState();
        errorState = buildErrorState();

        resultsList.setPadding(new Insets(2, 6, 8, 2));
        resultsScroll = new ScrollPane(resultsList);
        resultsScroll.setFitToWidth(true);
        resultsScroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
        resultsScroll.setVbarPolicy(ScrollPane.ScrollBarPolicy.AS_NEEDED);
        resultsScroll.getStyleClass().add("scroll-transparent");
        resultsScroll.setMinHeight(0);
        VBox.setVgrow(resultsScroll, Priority.ALWAYS);

        // Scroll infinito: ao passar de NEAR_END a próxima página (já baixada em
        // segundo plano) entra na lista na hora; no fim de verdade, se ainda não
        // chegou, mostra o indicador de carregamento.
        resultsScroll.vvalueProperty().addListener((obs, old, value) -> {
            double v = value.doubleValue();
            if (DEBUG) {
                System.err.println("[busca] scroll v=" + String.format("%.2f", v) + " prefetched=" + (prefetched != null)
                        + " prefetching=" + prefetching + " hasMore=" + hasMore + " loadingMore=" + loadingMore);
            }
            if (v >= NEAR_END) {
                appendIfReady();
            }
            if (v >= BOTTOM) {
                ensureNext();
            }
        });
        bottomCheck.setOnFinished(event -> {
            if (resultsScroll.getVvalue() >= BOTTOM) {
                ensureNext();
            }
        });
        // Preparo preditivo: a cada parada da rolagem (ou mudança do tamanho
        // da lista) o que está visível vai para a frente da fila de preparo e
        // o que saiu da tela sai dela — rolar rápido não desperdiça banda.
        prepDebounce.setOnFinished(event -> updatePrepWindow());
        resultsScroll.vvalueProperty().addListener((obs, old, value) -> prepDebounce.playFromStart());
        resultsScroll.viewportBoundsProperty().addListener((obs, old, value) -> prepDebounce.playFromStart());
        visibleProperty().addListener((obs, was, now) -> {
            if (now) {
                Platform.runLater(this::updatePrepWindow);
            } else {
                ctx.playback.setSearchPrep(List.of(), List.of());
                ctx.playback.hoverPrep(null);
            }
        });

        summaryLabel.getStyleClass().add("results-summary");

        footerSpinner.setPrefSize(16, 16);
        footerSpinner.setMaxSize(16, 16);
        footerSpinner.setMinSize(16, 16);
        footerSpinner.getStyleClass().add("accent-spinner");
        footerLabel.getStyleClass().add("results-footer-text");
        footer.setAlignment(Pos.CENTER);
        footer.getChildren().addAll(footerSpinner, footerLabel);
        footer.setVisible(false);
        footer.setManaged(false);

        resultsContainer = new VBox(8, summaryLabel, resultsScroll, footer);
        VBox.setVgrow(resultsScroll, Priority.ALWAYS);

        contentStack.getChildren().addAll(emptyState, loadingState, errorState, resultsContainer);
        VBox.setVgrow(contentStack, Priority.ALWAYS);
        contentStack.setMinHeight(0);

        getChildren().addAll(searchBar, chips, contentStack);
        showOnly(emptyState);

        ctx.playlist.items().addListener((ListChangeListener<Video>) change -> refreshCards());
        ctx.downloadStore.addListener(() -> Platform.runLater(this::refreshCards));
    }

    // ---------------------------------------------------------------- ações

    private void startNewSearch() {
        String query = searchField.getText() == null ? "" : searchField.getText().trim();
        if (query.isEmpty()) {
            host.toast("Digite um termo para pesquisar.", ToastType.INFO);
            searchField.requestFocus();
            return;
        }
        long gen = generation.incrementAndGet();
        currentQuery = query;
        nextPage = 1;
        totalLoaded = 0;
        lastElapsedMs = 0;
        hasMore = true;
        searching = true;
        loadingMore = false;
        prefetched = null;
        prefetching = false;
        prefetchError = null;
        lastPrefetchAttempt = 0;
        seenIds.clear();
        cards.clear();
        resultsList.getChildren().clear();
        ctx.playback.setSearchPrep(List.of(), List.of());
        ctx.playback.hoverPrep(null);
        updateFooter();

        setSearchingUi(true);
        loadingTitle.setText("Buscando no YouTube...");
        loadingSubtitle.setText("Trazendo os resultados na mesma ordem da pesquisa do YouTube.");
        showOnly(loadingState);

        Thread.ofVirtual().name("palco-search").start(() -> {
            try {
                SearchOutcome outcome = ctx.searchService.search(query, 1);
                Platform.runLater(() -> {
                    if (gen != generation.get()) {
                        return;
                    }
                    searching = false;
                    setSearchingUi(false);
                    appendOutcome(outcome, true);
                    showOnly(resultsContainer);
                    Platform.runLater(() -> resultsScroll.setVvalue(0));
                });
            } catch (Throwable t) {
                Platform.runLater(() -> {
                    if (gen != generation.get()) {
                        return;
                    }
                    searching = false;
                    setSearchingUi(false);
                    applyError(t);
                });
            }
        });
    }

    /**
     * Busca a próxima página em segundo plano assim que a página atual é
     * exibida. Quando o operador rola até perto do fim, ela já está pronta e
     * entra na lista sem espera.
     */
    private void prefetchNext() {
        if (searching || prefetching || prefetched != null || prefetchError != null
                || !hasMore || currentQuery.isBlank()) {
            if (DEBUG) {
                System.err.println("[busca] prefetch ignorado: searching=" + searching + " prefetching=" + prefetching
                        + " prefetched=" + (prefetched != null) + " erro=" + prefetchError + " hasMore=" + hasMore
                        + " q='" + currentQuery + "'");
            }
            return;
        }
        if (DEBUG) {
            System.err.println("[busca] prefetch página " + nextPage + " de '" + currentQuery + "'");
        }
        long gen = generation.get();
        String query = currentQuery;
        int page = nextPage;
        prefetching = true;
        lastPrefetchAttempt = System.currentTimeMillis();
        Thread.ofVirtual().name("palco-search-next").start(() -> {
            try {
                SearchOutcome outcome = ctx.searchService.search(query, page);
                Platform.runLater(() -> {
                    if (gen != generation.get()) {
                        return;
                    }
                    prefetching = false;
                    prefetched = outcome;
                    if (DEBUG) {
                        System.err.println("[busca] prefetch pronto: " + outcome.results().size() + " itens, v="
                                + String.format("%.2f", resultsScroll.getVvalue()));
                    }
                    if (resultsScroll.getVvalue() >= NEAR_END) {
                        appendIfReady();
                    }
                });
            } catch (Throwable t) {
                Platform.runLater(() -> {
                    if (gen != generation.get()) {
                        return;
                    }
                    prefetching = false;
                    loadingMore = false;
                    if (DEBUG) {
                        System.err.println("[busca] prefetch falhou: " + t);
                    }
                    prefetchError = t.getMessage() == null || t.getMessage().isBlank()
                            ? "Não foi possível carregar mais vídeos." : t.getMessage();
                    updateFooter();
                });
            }
        });
    }

    /** A próxima página já chegou e o operador está perto do fim: entra na lista. */
    private void appendIfReady() {
        if (prefetched == null || searching) {
            return;
        }
        SearchOutcome outcome = prefetched;
        prefetched = null;
        loadingMore = false;
        prefetchError = null;
        appendOutcome(outcome, false);
    }

    /** Operador no fim da lista: garante que a próxima página venha (ou tenta de novo). */
    private void ensureNext() {
        if (searching || !hasMore || currentQuery.isBlank()) {
            return;
        }
        if (prefetched != null) {
            appendIfReady();
            return;
        }
        if (prefetchError != null) {
            // Nova tentativa quando o operador insiste em rolar até o fim.
            if (System.currentTimeMillis() - lastPrefetchAttempt > 4000) {
                prefetchError = null;
                loadingMore = false;
                updateFooter();
                prefetchNext();
            }
            return;
        }
        if (!prefetching) {
            prefetchNext();
        }
        if (!loadingMore) {
            loadingMore = true;
            updateFooter();
        }
    }

    private void appendOutcome(SearchOutcome outcome, boolean firstPage) {
        int added = 0;
        List<Video> fresh = new ArrayList<>();
        for (Video video : outcome.results()) {
            if (!seenIds.add(video.id)) {
                continue;
            }
            fresh.add(video);
            VideoCard card = new VideoCard(ctx, host, video);
            cards.add(card);
            resultsList.getChildren().add(card);
            added++;
        }
        totalLoaded += added;
        lastElapsedMs = firstPage ? outcome.elapsedMs() : lastElapsedMs;
        nextPage = outcome.page() + 1;
        hasMore = outcome.hasMore();
        updateFooter();
        updateSummary();

        ctx.thumbnails.prefetch(fresh);
        // Os cartões que ficaram visíveis (e os dois logo abaixo da dobra) já
        // entram no preparo: link resolvido e janela de partida no cache local
        // antes do clique. Vale para a primeira página e para as seguintes.
        Platform.runLater(() -> {
            resultsList.applyCss();
            resultsList.layout();
            updatePrepWindow();
        });

        // Já deixa a próxima página sendo buscada em segundo plano.
        prefetchNext();
        // Se a tela é alta e a página não encheu a janela, continua carregando.
        Platform.runLater(bottomCheck::playFromStart);
    }

    private void updateSummary() {
        String elapsed = String.format(Locale.forLanguageTag("pt-BR"), "%.1f", lastElapsedMs / 1000.0);
        summaryLabel.setText("Resultados do YouTube · " + totalLoaded
                + (totalLoaded == 1 ? " vídeo carregado" : " vídeos carregados")
                + " · primeira página em " + elapsed + " s · role para carregar mais");
    }

    private void updateFooter() {
        if (loadingMore) {
            footerSpinner.setVisible(true);
            footerSpinner.setManaged(true);
            footerLabel.setText("Carregando mais vídeos...");
            footer.setVisible(true);
            footer.setManaged(true);
        } else if (prefetchError != null) {
            footerSpinner.setVisible(false);
            footerSpinner.setManaged(false);
            footerLabel.setText(prefetchError + " Role até o fim para tentar novamente.");
            footer.setVisible(true);
            footer.setManaged(true);
        } else if (!hasMore && totalLoaded > 0) {
            footerSpinner.setVisible(false);
            footerSpinner.setManaged(false);
            footerLabel.setText("Fim dos resultados · " + totalLoaded + (totalLoaded == 1 ? " vídeo" : " vídeos"));
            footer.setVisible(true);
            footer.setManaged(true);
        } else {
            footer.setVisible(false);
            footer.setManaged(false);
        }
    }

    private void applyError(Throwable t) {
        String message = t.getMessage();
        if (message == null || message.isBlank()) {
            message = "Erro inesperado: " + t.getClass().getSimpleName();
        }
        errorLabel.setText(message);
        showOnly(errorState);
    }

    private void setSearchingUi(boolean busy) {
        searchButton.setDisable(busy);
        if (busy) {
            ProgressIndicator spinner = new ProgressIndicator();
            spinner.setPrefSize(15, 15);
            spinner.setMaxSize(15, 15);
            spinner.setMinSize(15, 15);
            spinner.getStyleClass().add("button-spinner");
            searchButton.setText("Pesquisando...");
            searchButton.setGraphic(spinner);
        } else {
            searchButton.setText("Pesquisar");
            searchButton.setGraphic(Icons.icon("search", 16, "#FFFFFF"));
        }
    }

    private void refreshCards() {
        for (VideoCard card : cards) {
            card.refreshState();
        }
    }

    private void showOnly(Node node) {
        for (Node child : new Node[]{emptyState, loadingState, errorState, resultsContainer}) {
            boolean visible = child == node;
            child.setVisible(visible);
            child.setManaged(visible);
        }
    }

    public void onShown() {
        refreshCards();
        Platform.runLater(this::updatePrepWindow);
        Platform.runLater(searchField::requestFocus);
    }

    /**
     * Informa ao preparo o que está visível na lista (na ordem da tela) e o
     * que vem logo abaixo da dobra. O que saiu da tela sai da fila de preparo.
     */
    private void updatePrepWindow() {
        if (!isVisible() || cards.isEmpty() || resultsScroll.getScene() == null) {
            return;
        }
        javafx.geometry.Bounds viewport = resultsScroll.localToScene(resultsScroll.getBoundsInLocal());
        if (viewport == null || viewport.getHeight() <= 0) {
            return;
        }
        List<Video> visible = new ArrayList<>();
        List<Video> ahead = new ArrayList<>();
        for (VideoCard card : cards) {
            javafx.geometry.Bounds b = card.localToScene(card.getBoundsInLocal());
            if (b == null || b.getHeight() <= 0) {
                continue;
            }
            boolean onScreen = b.getMaxY() > viewport.getMinY() + 4 && b.getMinY() < viewport.getMaxY() - 4;
            if (onScreen) {
                if (visible.size() < PREP_VISIBLE_MAX) {
                    visible.add(card.video());
                }
            } else if (b.getMinY() >= viewport.getMaxY() - 4 && ahead.size() < PREP_AHEAD_COUNT) {
                ahead.add(card.video());
            }
        }
        ctx.playback.setSearchPrep(visible, ahead);
    }

    // --------------------------------------------------------------- estados

    private VBox buildEmptyState() {
        VBox box = new VBox(14);
        box.setAlignment(Pos.CENTER);
        box.setPadding(new Insets(26, 20, 30, 20));
        box.setMaxSize(Double.MAX_VALUE, Double.MAX_VALUE);

        StackPane iconCircle = new StackPane(Icons.icon("film", 34, "#FF6A5C"));
        iconCircle.getStyleClass().add("empty-icon");
        iconCircle.setMinSize(86, 86);
        iconCircle.setPrefSize(86, 86);
        iconCircle.setMaxSize(86, 86);

        Label title = new Label("O que vai passar na tela do show?");
        title.getStyleClass().add("empty-title");
        Label subtitle = new Label("Pesquise no YouTube como você faria no site. Os vídeos aparecem na mesma ordem, "
                + "com miniatura, canal e duração; ao rolar até o fim, a próxima página entra sozinha. Confira na "
                + "Prévia, monte a Fila e toque na tela grande.");
        subtitle.getStyleClass().add("empty-subtitle");
        subtitle.setWrapText(true);
        subtitle.setMaxWidth(660);
        subtitle.setTextAlignment(javafx.scene.text.TextAlignment.CENTER);

        HBox features = new HBox(14);
        features.setAlignment(Pos.CENTER);
        features.setMaxWidth(900);
        features.getChildren().addAll(
                featureCard("search", "Igual à busca do YouTube",
                        "Resultados na mesma ordem do YouTube, com miniatura, canal, duração e scroll infinito."),
                featureCard("monitor", "Duas telas",
                        "O operador controla tudo. A tela do show abre em fullscreen só quando o vídeo começa."),
                featureCard("download", "Baixar pela Fila",
                        "Toque online por padrão. Para tocar offline, adicione o vídeo à Fila e baixe por lá; o app passa a usar o arquivo local.")
        );
        box.getChildren().addAll(iconCircle, title, subtitle, features);
        return box;
    }

    private VBox featureCard(String icon, String title, String description) {
        StackPane iconBox = new StackPane(Icons.icon(icon, 18, "#FF8B7E"));
        iconBox.getStyleClass().add("feature-icon");
        iconBox.setMinSize(36, 36);
        iconBox.setPrefSize(36, 36);
        iconBox.setMaxSize(36, 36);
        Label titleLabel = new Label(title);
        titleLabel.getStyleClass().add("feature-title");
        Label descLabel = new Label(description);
        descLabel.getStyleClass().add("feature-desc");
        descLabel.setWrapText(true);
        VBox card = new VBox(7, iconBox, titleLabel, descLabel);
        card.getStyleClass().add("feature-card");
        card.setPrefWidth(262);
        card.setMaxWidth(280);
        HBox.setHgrow(card, Priority.ALWAYS);
        return card;
    }

    private VBox buildLoadingState() {
        VBox box = new VBox(12);
        box.setAlignment(Pos.CENTER);
        box.setPadding(new Insets(22, 20, 20, 20));
        box.setMaxSize(Double.MAX_VALUE, Double.MAX_VALUE);

        ProgressIndicator spinner = new ProgressIndicator();
        spinner.setPrefSize(38, 38);
        spinner.setMaxSize(38, 38);
        spinner.getStyleClass().add("accent-spinner");
        loadingTitle.getStyleClass().add("loading-title");
        loadingSubtitle.getStyleClass().add("loading-subtitle");

        VBox skeleton = new VBox(12);
        skeleton.setMaxWidth(920);
        skeleton.setPrefWidth(920);
        for (int i = 0; i < 3; i++) {
            skeleton.getChildren().add(skeletonRow());
        }
        box.getChildren().addAll(spinner, loadingTitle, loadingSubtitle, skeleton);
        return box;
    }

    private HBox skeletonRow() {
        Region image = new Region();
        image.getStyleClass().addAll("skeleton", "skeleton-image");
        image.setMinSize(246, 138);
        image.setPrefSize(246, 138);
        image.setMaxSize(246, 138);
        Region line1 = new Region();
        line1.getStyleClass().addAll("skeleton", "skeleton-line");
        line1.setMaxWidth(460);
        line1.setMinHeight(14);
        Region line2 = new Region();
        line2.getStyleClass().addAll("skeleton", "skeleton-line");
        line2.setMaxWidth(260);
        VBox body = new VBox(10, line1, line2);
        HBox.setHgrow(body, Priority.ALWAYS);
        HBox row = new HBox(18, image, body);
        row.setAlignment(Pos.CENTER_LEFT);
        row.getStyleClass().add("skeleton-card");
        row.setPadding(new Insets(12));
        return row;
    }

    private VBox buildErrorState() {
        VBox box = new VBox(12);
        box.setAlignment(Pos.CENTER);
        box.setPadding(new Insets(40, 20, 30, 20));
        box.setMaxSize(Double.MAX_VALUE, Double.MAX_VALUE);

        StackPane iconCircle = new StackPane(Icons.icon("warning", 28, "#FF7A6E"));
        iconCircle.getStyleClass().add("error-icon");
        iconCircle.setMinSize(70, 70);
        iconCircle.setPrefSize(70, 70);
        iconCircle.setMaxSize(70, 70);
        Label title = new Label("Não foi possível concluir a busca");
        title.getStyleClass().add("empty-title");
        title.setStyle("-fx-font-size: 21px;");
        errorLabel.getStyleClass().add("empty-subtitle");
        errorLabel.setWrapText(true);
        errorLabel.setMaxWidth(620);
        errorLabel.setTextAlignment(javafx.scene.text.TextAlignment.CENTER);
        Button retry = Ui.button("Tentar novamente", "refresh", "btn", "btn-primary");
        retry.setOnAction(event -> startNewSearch());
        box.getChildren().addAll(iconCircle, title, errorLabel, retry);
        return box;
    }
}
