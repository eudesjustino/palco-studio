package br.com.palco.ui;

import br.com.palco.AppContext;
import br.com.palco.core.AppSettings;
import br.com.palco.core.Diag;
import br.com.palco.core.DiagnosticExporter;
import br.com.palco.domain.ScreenOption;
import br.com.palco.media.ShowIdleImage;
import br.com.palco.media.session.MediaSession;
import br.com.palco.tools.BinaryManager;
import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.geometry.Rectangle2D;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.Slider;
import javafx.scene.control.Spinner;
import javafx.scene.control.SpinnerValueFactory;
import javafx.scene.control.TextField;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.stage.Screen;
import javafx.util.StringConverter;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

/**
 * Área administrativa: monitores, comportamento da tela do show, qualidade
 * de reprodução e dependências externas.
 */
public final class AdminView extends VBox {
    private final AppContext ctx;
    private final MainWindow host;

    private final ComboBox<ScreenOption> operatorScreen = new ComboBox<>();
    private final ComboBox<ScreenOption> showScreen = new ComboBox<>();
    private final Label screensInfo = new Label();
    private final ToggleSwitch operatorMaximized = new ToggleSwitch();
    private final ToggleSwitch showAlwaysOnTop = new ToggleSwitch();
    private final ToggleSwitch showCloseAtEnd = new ToggleSwitch();
    private final ToggleSwitch showHideCursor = new ToggleSwitch();
    private final ToggleSwitch showMirrorFrameExact = new ToggleSwitch();
    private final ToggleSwitch autoAdvance = new ToggleSwitch();
    private final ComboBox<String> quality = new ComboBox<>();
    private final Slider showVolume = new Slider(0, 100, 80);
    private final Label showVolumeValue = new Label("80%");
    private final Label showIdleImageName = new Label("Tela preta (padrão)");
    private String showIdleImage = "";
    private final Spinner<Integer> searchLimit = new Spinner<>();
    private final Spinner<Integer> fadeOutMs = new Spinner<>();
    private final Spinner<Integer> showStopFadeMs = new Spinner<>();
    private final TextField downloadDir = new TextField();
    private final ToggleSwitch pluginEnabled = new ToggleSwitch();
    private final TextField pluginPort = new TextField();
    private final Label pluginStatus = new Label();
    private final BinaryManager binaries;
    private final Label ytDlpSummary = new Label("—");
    private final Label quickJsSummary = new Label("—");
    private final Label ffmpegSummary = new Label("—");
    private final ComboBox<String> videoEngine = new ComboBox<>();
    private final Label engineStatus = new Label();
    private final Label sourceStatus = new Label();
    private final ToggleSwitch cultoMode = new ToggleSwitch();
    private final Spinner<Integer> cacheMaxMb = new Spinner<>();
    private final Spinner<Integer> cachePrefetchSeconds = new Spinner<>();
    private final Label cacheStatus = new Label();
    private final Label dataDirLabel = new Label();
    private final Label mediaSessionsLabel = new Label("Nenhuma sessão de mídia aberta ainda");
    private final Label lastDiagnosticLabel = new Label("Nenhum diagnóstico exportado ainda");

    private boolean loading;

    public AdminView(AppContext ctx, MainWindow host) {
        this.ctx = ctx;
        this.host = host;
        this.binaries = new BinaryManager(ctx.paths, ctx::settings, ctx.ytDlp);
        setSpacing(14);
        setPadding(new Insets(22, 30, 12, 30));

        // ------------------------------------------------------------ conteúdo
        VBox content = new VBox(16);
        content.setPadding(new Insets(0, 4, 26, 2));
        content.setMaxWidth(1060);

        content.getChildren().addAll(
                buildScreensPanel(),
                buildShowPanel(),
                buildFadePanel(),
                buildPluginPanel(),
                buildBinariesPanel(),
                buildDependenciesPanel(),
                buildFooter()
        );

        ScrollPane scroll = new ScrollPane(content);
        scroll.setFitToWidth(true);
        scroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
        scroll.getStyleClass().add("scroll-transparent");
        VBox.setVgrow(scroll, Priority.ALWAYS);
        scroll.setMinHeight(0);

        getChildren().addAll(scroll);

        configureControls();
        loadFromSettings();
    }

    private void configureControls() {
        StringConverter<ScreenOption> converter = new StringConverter<>() {
            @Override
            public String toString(ScreenOption option) {
                return option == null ? "" : option.label();
            }

            @Override
            public ScreenOption fromString(String string) {
                return null;
            }
        };
        operatorScreen.setConverter(converter);
        showScreen.setConverter(converter);
        operatorScreen.getStyleClass().add("palco-combo");
        showScreen.getStyleClass().add("palco-combo");
        operatorScreen.setMaxWidth(Double.MAX_VALUE);
        showScreen.setMaxWidth(Double.MAX_VALUE);
        refreshScreens();

        quality.getItems().setAll("720p (HD)", "1080p (Full HD)", "1440p (2K)", "2160p (4K)");
        quality.getStyleClass().add("palco-combo");
        quality.setPrefWidth(190);
        videoEngine.getItems().setAll("Automático (libmpv; VLC como reserva)", "libmpv (motor de produção)", "VLC (reserva)");
        videoEngine.getStyleClass().add("palco-combo");
        videoEngine.setPrefWidth(300);

        showVolume.getStyleClass().add("accent-slider");
        showVolume.setPrefWidth(220);
        showVolume.valueProperty().addListener((obs, old, value) ->
                showVolumeValue.setText(Math.round(value.doubleValue()) + "%"));

        searchLimit.setValueFactory(new SpinnerValueFactory.IntegerSpinnerValueFactory(4, 50, 20, 1));
        searchLimit.setEditable(false);
        searchLimit.getStyleClass().add("palco-spinner");
        fadeOutMs.setValueFactory(new SpinnerValueFactory.IntegerSpinnerValueFactory(0, 10_000, 1500, 100));
        fadeOutMs.setEditable(false);
        fadeOutMs.getStyleClass().add("palco-spinner");
        fadeOutMs.setPrefWidth(130);
        showStopFadeMs.setValueFactory(new SpinnerValueFactory.IntegerSpinnerValueFactory(0, 5_000, 700, 100));
        showStopFadeMs.setEditable(false);
        showStopFadeMs.getStyleClass().add("palco-spinner");
        showStopFadeMs.setPrefWidth(130);
        pluginPort.setPrefWidth(96);
        pluginPort.setMinWidth(96);
        pluginPort.setMaxWidth(96);
        pluginPort.getStyleClass().add("dialog-field");
        searchLimit.setPrefWidth(110);
        cacheMaxMb.setValueFactory(new SpinnerValueFactory.IntegerSpinnerValueFactory(256, 102_400, 2048, 256));
        cacheMaxMb.setEditable(false);
        cacheMaxMb.getStyleClass().add("palco-spinner");
        cacheMaxMb.setPrefWidth(140);
        cachePrefetchSeconds.setValueFactory(new SpinnerValueFactory.IntegerSpinnerValueFactory(3, 120, 10, 1));
        cachePrefetchSeconds.setEditable(false);
        cachePrefetchSeconds.getStyleClass().add("palco-spinner");
        cachePrefetchSeconds.setPrefWidth(120);
        cacheStatus.getStyleClass().add("status-value");
        cacheStatus.setWrapText(true);

        for (TextField field : new TextField[]{downloadDir}) {
            field.getStyleClass().add("palco-field");
            field.setPrefHeight(36);
        }
        downloadDir.setPromptText("Padrão: pasta de dados do Palco");
        HBox.setHgrow(downloadDir, Priority.ALWAYS);

        engineStatus.getStyleClass().add("status-value");
        engineStatus.setWrapText(true);
        sourceStatus.getStyleClass().add("status-value");
        sourceStatus.setWrapText(true);
        dataDirLabel.getStyleClass().add("status-value");
        dataDirLabel.setWrapText(true);
        screensInfo.getStyleClass().add("field-hint");
    }

    private void refreshScreens() {
        int operatorIndex = selectedIndex(operatorScreen, ctx.settings().operatorScreen);
        int showIndex = selectedIndex(showScreen, ctx.settings().showScreen);
        List<ScreenOption> options = new ArrayList<>();
        List<Screen> screens = Screen.getScreens();
        Screen primary = Screen.getPrimary();
        for (int i = 0; i < screens.size(); i++) {
            Screen screen = screens.get(i);
            Rectangle2D b = screen.getBounds();
            boolean isPrimary = screen.equals(primary);
            String label = "Monitor " + (i + 1) + " — " + Math.round(b.getWidth()) + "×" + Math.round(b.getHeight())
                    + (isPrimary ? " (principal)" : "");
            options.add(new ScreenOption(i, label, b.getMinX(), b.getMinY(), b.getWidth(), b.getHeight(), isPrimary));
        }
        operatorScreen.getItems().setAll(options);
        showScreen.getItems().setAll(options);
        selectClamped(operatorScreen, operatorIndex);
        selectClamped(showScreen, showIndex);
        screensInfo.setText(screens.size() == 1
                ? "1 monitor detectado. Com apenas um monitor, a tela do show abre em fullscreen sobre ele."
                : screens.size() + " monitores detectados. A tela do show abre no monitor escolhido, em fullscreen.");
    }

    private static int selectedIndex(ComboBox<ScreenOption> combo, int fallback) {
        ScreenOption value = combo.getValue();
        return value == null ? fallback : value.index();
    }

    private static void selectClamped(ComboBox<ScreenOption> combo, int index) {
        if (combo.getItems().isEmpty()) {
            return;
        }
        int clamped = Math.max(0, Math.min(index, combo.getItems().size() - 1));
        combo.getSelectionModel().select(clamped);
    }

    // ------------------------------------------------------------- painéis

    private VBox buildScreensPanel() {
        VBox panel = panel("Telas", "Escolha em qual monitor cada janela deve abrir. A tela do operador concentra todo o controle.");
        HBox cards = new HBox(14);
        cards.setAlignment(Pos.TOP_LEFT);

        VBox operatorCard = screenCard("monitor", "Tela do operador",
                "Abre maximizada e reúne busca, fila, prévia e controles do show.",
                operatorScreen, toggleRow("Abrir maximizada", operatorMaximized));
        VBox showCard = screenCard("tv", "Tela do show",
                "Abre em fullscreen somente quando um vídeo começa. Sem botões, barras ou cursor.",
                showScreen, hintRow("Sempre em tela cheia · controle remoto pelo operador"));
        HBox.setHgrow(operatorCard, Priority.ALWAYS);
        HBox.setHgrow(showCard, Priority.ALWAYS);
        cards.getChildren().addAll(operatorCard, showCard);

        Button refresh = Ui.button("Atualizar monitores", "refresh", "btn", "btn-ghost", "btn-compact");
        refresh.setOnAction(event -> {
            refreshScreens();
            host.toast("Lista de monitores atualizada.", ToastType.INFO);
        });
        HBox footer = new HBox(10, refresh, screensInfo);
        footer.setAlignment(Pos.CENTER_LEFT);
        HBox.setHgrow(screensInfo, Priority.ALWAYS);

        panel.getChildren().addAll(cards, footer);
        return panel;
    }

    private VBox screenCard(String icon, String title, String description, ComboBox<ScreenOption> combo, Node extra) {
        StackPane iconBox = new StackPane(Icons.icon(icon, 19, "#FF8B7E"));
        iconBox.getStyleClass().add("feature-icon");
        iconBox.setMinSize(38, 38);
        iconBox.setPrefSize(38, 38);
        iconBox.setMaxSize(38, 38);
        Label titleLabel = new Label(title);
        titleLabel.getStyleClass().add("screen-card-title");
        Label desc = new Label(description);
        desc.getStyleClass().add("screen-card-desc");
        desc.setWrapText(true);
        Label monitorLabel = new Label("Monitor");
        monitorLabel.getStyleClass().add("field-label");
        VBox card = new VBox(8, new HBox(10, iconBox, titleLabel), desc, monitorLabel, combo, extra);
        card.getStyleClass().add("screen-card");
        card.setMaxWidth(Double.MAX_VALUE);
        card.setMinWidth(0);
        HBox.setHgrow(card, Priority.ALWAYS);
        return card;
    }

    private HBox toggleRow(String text, ToggleSwitch toggle) {
        Label label = new Label(text);
        label.getStyleClass().add("inline-toggle-label");
        HBox row = new HBox(8, toggle, label);
        row.setAlignment(Pos.CENTER_LEFT);
        return row;
    }

    private Label hintRow(String text) {
        Label label = new Label(text);
        label.getStyleClass().add("field-hint");
        label.setWrapText(true);
        return label;
    }

    private VBox buildShowPanel() {
        VBox panel = panel("Tela do show", "Comportamento da exibição fullscreen e padrões de reprodução.");
        panel.getChildren().addAll(
                settingRow("Sempre no topo", "Mantém a tela do show acima de outras janelas do sistema.", showAlwaysOnTop),
                settingRow("Avançar automaticamente", "Ao terminar um vídeo, toca o próximo item da fila.", autoAdvance),
                settingRow("Fechar ao terminar a fila", "Quando o último vídeo termina (ou a fila acaba), a tela do show é fechada.", showCloseAtEnd),
                settingRow("Ocultar o cursor", "O mouse fica invisível sobre a tela do show.", showHideCursor),
                settingRow("Ao vivo quadro a quadro (recomendado)",
                        "A aba “Ao vivo” mostra exatamente o mesmo quadro da tela do show: o vídeo é "
                                + "decodificado uma única vez e a mesma imagem vai para as duas telas (menos CPU e "
                                + "sem atraso). Desligado, a aba usa um segundo player (espelho). Se o modo quadro a "
                                + "quadro não funcionar em algum vídeo, o app repete automaticamente com o segundo player.",
                        showMirrorFrameExact),
                settingRow("Qualidade máxima", "Limite de resolução usado ao tocar online e ao baixar.", quality),
                settingRow("Volume padrão do show", "Volume inicial da tela do show (0 a 100).",
                        new HBox(10, showVolume, showVolumeValue)),
                settingRow("Imagem de espera do show",
                        "Aparece na tela do show enquanto o vídeo carrega (depois de “Tocar no show”). "
                                + "Sem imagem, a tela fica preta — é o padrão. Aceita PNG, JPG, GIF ou BMP.",
                        buildIdleImageControls())
        );
        showVolumeValue.getStyleClass().add("slider-value");
        return panel;
    }

    private HBox buildIdleImageControls() {
        showIdleImageName.getStyleClass().add("slider-value");
        showIdleImageName.setPrefWidth(170);
        showIdleImageName.setMinWidth(110);
        showIdleImageName.setMaxWidth(170);
        Button pick = Ui.button("Escolher imagem…", "monitor", "btn", "btn-soft", "btn-compact");
        pick.setMinWidth(javafx.scene.layout.Region.USE_PREF_SIZE);
        Ui.tooltip(pick, "Escolher a imagem (PNG, JPG, GIF ou BMP) exibida na tela do show enquanto o vídeo carrega");
        pick.setOnAction(event -> pickIdleImage());
        Button black = Ui.button("Tela preta", "close", "btn", "btn-ghost", "btn-compact");
        black.setMinWidth(javafx.scene.layout.Region.USE_PREF_SIZE);
        Ui.tooltip(black, "Voltar ao padrão: tela preta enquanto o vídeo carrega");
        black.setOnAction(event -> {
            showIdleImage = "";
            refreshIdleImageName();
        });
        HBox box = new HBox(8, showIdleImageName, pick, black);
        box.setAlignment(Pos.CENTER_RIGHT);
        return box;
    }

    private void pickIdleImage() {
        javafx.stage.FileChooser chooser = new javafx.stage.FileChooser();
        chooser.setTitle("Imagem de espera da tela do show");
        chooser.getExtensionFilters().addAll(
                new javafx.stage.FileChooser.ExtensionFilter("Imagens (PNG, JPG, GIF, BMP)", "*.png", "*.jpg", "*.jpeg", "*.gif", "*.bmp"),
                new javafx.stage.FileChooser.ExtensionFilter("Todos os arquivos", "*.*"));
        Path current = ShowIdleImage.fileOf(showIdleImage);
        if (current != null && current.getParent() != null && java.nio.file.Files.isDirectory(current.getParent())) {
            chooser.setInitialDirectory(current.getParent().toFile());
        } else {
            Path downloads = ctx.paths.resolveDownloadDir(ctx.settings().downloadDir);
            if (java.nio.file.Files.isDirectory(downloads)) {
                chooser.setInitialDirectory(downloads.toFile());
            }
        }
        java.io.File picked = chooser.showOpenDialog(host.stage());
        if (picked != null) {
            showIdleImage = picked.getAbsolutePath();
            refreshIdleImageName();
        }
    }

    private void refreshIdleImageName() {
        Path file = ShowIdleImage.fileOf(showIdleImage);
        if (showIdleImage == null || showIdleImage.isBlank()) {
            showIdleImageName.setText("Tela preta (padrão)");
            Ui.tooltip(showIdleImageName, "Nenhuma imagem: a tela do show fica preta enquanto o vídeo carrega");
        } else if (file == null) {
            showIdleImageName.setText("Arquivo inválido");
            Ui.tooltip(showIdleImageName, showIdleImage + " — use PNG, JPG, GIF ou BMP existente; a tela ficará preta");
        } else {
            showIdleImageName.setText(file.getFileName().toString());
            Ui.tooltip(showIdleImageName, file.toString());
        }
    }

    private VBox buildFadePanel() {
        VBox panel = panel("Fade-out (fim dos vídeos e encerramento do show)",
                "Nos últimos instantes de cada vídeo o som e a imagem caem suavemente até zero e o quadro "
                        + "final fica preto — na prévia, na tela do show e na aba Ao vivo. O botão "
                        + "“Encerrar show” também escurece antes de fechar o telão.");
        panel.getChildren().addAll(
                settingRow("Fade no fim do vídeo (ms)",
                        "Duração do fade-out nos últimos instantes de cada vídeo, em milissegundos "
                                + "(0 desliga o fade). Padrão: 1500 (1,5 s). Clipes curtos usam no máximo "
                                + "a metade do vídeo.", fadeOutMs),
                settingRow("Fade ao encerrar o show (ms)",
                        "Duração do fade quando você clica em “Encerrar show”, em milissegundos "
                                + "(0 fecha na hora). Padrão: 700 (0,7 s). A tecla Esc encerra o show do mesmo jeito.",
                        showStopFadeMs)
        );
        return panel;
    }

    private VBox buildPluginPanel() {
        VBox panel = panel("Plugin do navegador (extensão do Chrome/Edge)",
                "Adicione vídeos do YouTube à fila enquanto navega: na página do vídeo aparece o botão "
                        + "“Adicionar à fila do Palco” e o ícone do plugin mostra os vídeos do YouTube que estão "
                        + "na fila, com opção de remover. O plugin conversa com o Palco por um endereço local "
                        + "(127.0.0.1), acessível só neste computador.");

        Label steps = new Label("""
                1. Extraia a pasta “plugin” (ou o arquivo PalcoStudio-Plugin-1.0.0.zip) que vem junto com o Palco Studio.
                2. No Chrome ou Edge, abra chrome://extensions (ou edge://extensions) e ligue o “Modo do desenvolvedor”.
                3. Clique em “Carregar sem compactação” e escolha a pasta plugin.
                4. Abra um vídeo no YouTube: o botão “Adicionar à fila do Palco” aparece ao lado de curtir e compartilhar.
                5. Clique no ícone do plugin na barra do navegador para ver e remover os vídeos do YouTube que estão na fila
                   (arquivos do computador não aparecem no plugin).""");
        steps.getStyleClass().add("plugin-steps");
        steps.setWrapText(true);
        steps.setMaxWidth(Double.MAX_VALUE);

        Button openFolder = Ui.button("Abrir pasta do plugin", "folder", "btn", "btn-soft", "btn-compact");
        openFolder.setOnAction(event -> host.openPath(pluginFolder()));
        Ui.tooltip(openFolder, "Abrir a pasta que deve ser escolhida em “Carregar sem compactação” no navegador");
        Label folderHint = new Label(pluginFolder().toString());
        folderHint.getStyleClass().add("field-hint");
        folderHint.setWrapText(true);
        HBox folderRow = new HBox(10, openFolder, folderHint);
        folderRow.setAlignment(Pos.CENTER_LEFT);

        panel.getChildren().addAll(
                groupTitle("Conexão"),
                settingRow("Servidor local do plugin", "Ligado por padrão. Desligue se não quiser que o navegador "
                        + "consiga adicionar ou remover vídeos da fila.", pluginEnabled),
                settingRow("Porta local", "Porta em 127.0.0.1 usada pelo plugin (padrão 47810). Só mude se outro "
                        + "programa já usar essa porta — o plugin procura sozinho nas 10 portas seguintes.", pluginPort),
                settingRow("Status", "Situação do servidor local que atende o plugin.", pluginStatus),
                groupTitle("Como instalar"),
                steps,
                folderRow
        );
        return panel;
    }

    /** Pasta do plugin que acompanha o pacote (ao lado do executável). */
    private Path pluginFolder() {
        return ctx.paths.appHome().resolve("plugin");
    }


    /** Painel dos binários externos: resumo de pasta/versão e botão para abrir o gerenciador. */
    private VBox buildBinariesPanel() {
        VBox panel = panel("Binários do aplicativo (yt-dlp, QuickJS e ffmpeg)",
                "Ferramentas externas que o Palco usa para buscar, tocar e baixar vídeos. Abra o gerenciador para ver "
                        + "a pasta e a versão de cada uma, atualizar para a última versão com um clique ou escolher "
                        + "uma versão publicada em “Versões...” — o download tem novas tentativas automáticas e o "
                        + "arquivo só substitui o atual depois de validado.");

        VBox rows = new VBox(
                summaryRow("yt-dlp", ytDlpSummary),
                summaryRow("QuickJS", quickJsSummary),
                summaryRow("ffmpeg", ffmpegSummary));
        Button manage = Ui.button("Gerenciar binários...", "sliders", "btn", "btn-soft", "btn-compact");
        manage.setMinWidth(javafx.scene.layout.Region.USE_PREF_SIZE);
        manage.setOnAction(event -> host.showModal(new BinariesModal(ctx, host, this::refreshBinaries)));
        Ui.tooltip(manage, "Abrir o gerenciador de binários: pasta, versão, atualizar para a última ou escolher uma versão de yt-dlp, QuickJS e ffmpeg");
        HBox actions = new HBox(manage);
        actions.setAlignment(Pos.CENTER_LEFT);

        panel.getChildren().addAll(rows, actions);
        return panel;
    }

    private static HBox summaryRow(String name, Label value) {
        Label key = new Label(name);
        key.getStyleClass().add("binary-summary-name");
        value.getStyleClass().add("status-value");
        value.setWrapText(true);
        HBox.setHgrow(value, Priority.ALWAYS);
        HBox row = new HBox(10, key, value);
        row.setAlignment(Pos.CENTER_LEFT);
        row.getStyleClass().add("binary-summary-row");
        return row;
    }

    /** Relê pasta e versão dos três binários (em segundo plano) para o resumo do painel. */
    private void refreshBinaries() {
        Thread.ofVirtual().name("palco-admin-bins").start(() -> {
            String yt = summaryOf(BinaryManager.YTDLP);
            String qjs = summaryOf(BinaryManager.QUICKJS);
            String ff = summaryOf(BinaryManager.FFMPEG);
            Platform.runLater(() -> {
                ytDlpSummary.setText(yt);
                quickJsSummary.setText(qjs);
                ffmpegSummary.setText(ff);
            });
        });
    }

    private String summaryOf(String id) {
        try {
            BinaryManager.Binary info = switch (id) {
                case BinaryManager.QUICKJS -> binaries.quickJs();
                case BinaryManager.FFMPEG -> binaries.ffmpeg();
                default -> binaries.ytDlp();
            };
            return BinaryManager.summary(info);
        } catch (RuntimeException e) {
            return "não foi possível ler agora";
        }
    }

    private VBox buildDependenciesPanel() {
        // O yt-dlp (caminho, versão e atualização) fica no painel "Binários do
        // aplicativo", acima; aqui ficam só a busca, os downloads e o diagnóstico.
        // Os cookies do YouTube são automáticos (o Palco mantém o próprio arquivo,
        // exportado do navegador padrão): não há nada para configurar aqui.
        VBox panel = panel("Busca, downloads e diagnóstico",
                "Resultados da busca, pasta dos downloads e o estado do player e do plugin.");

        downloadDir.setPrefWidth(210);
        downloadDir.setMinWidth(140);
        Button pickFolder = Ui.button("Escolher pasta", "folder", "btn", "btn-soft", "btn-compact");
        pickFolder.setMinWidth(javafx.scene.layout.Region.USE_PREF_SIZE);
        Ui.tooltip(pickFolder, "Escolher onde os vídeos baixados serão salvos (uma pasta por dia é criada dentro dela)");
        pickFolder.setOnAction(event -> {
            javafx.stage.DirectoryChooser chooser = new javafx.stage.DirectoryChooser();
            chooser.setTitle("Pasta para salvar os vídeos baixados");
            java.io.File current = ctx.paths.resolveDownloadDir(downloadDir.getText()).toFile();
            if (current.isDirectory()) {
                chooser.setInitialDirectory(current);
            }
            java.io.File picked = chooser.showDialog(host.stage());
            if (picked != null) {
                downloadDir.setText(picked.getAbsolutePath());
            }
        });
        Button openDownloads = Ui.button("Abrir pasta", "folder", "btn", "btn-ghost", "btn-compact");
        openDownloads.setMinWidth(javafx.scene.layout.Region.USE_PREF_SIZE);
        openDownloads.setOnAction(event -> host.openPath(ctx.paths.resolveDownloadDir(downloadDir.getText())));
        Ui.tooltip(openDownloads, "Abrir no explorador a pasta onde os vídeos estão sendo salvos");
        HBox downloadRow = new HBox(8, downloadDir, pickFolder, openDownloads);
        downloadRow.setAlignment(Pos.CENTER_LEFT);
        HBox.setHgrow(downloadDir, Priority.ALWAYS);

        Button openFolder = Ui.button("Abrir pasta de dados", "folder", "btn", "btn-ghost", "btn-compact");
        openFolder.setOnAction(event -> host.openPath(ctx.paths.dataDir()));

        panel.getChildren().addAll(
                groupTitle("Busca"),
                settingRow("Resultados por página", "Quantidade de vídeos em cada página da busca (4 a 50).", searchLimit),
                groupTitle("Downloads"),
                settingRow("Pasta de downloads", "Onde os vídeos baixados são salvos. Dentro dela o Palco cria uma pasta "
                        + "com a data do dia (ex.: 2026-12-25): os vídeos baixados no mesmo dia ficam juntos. "
                        + "Vazio usa a pasta de dados do Palco.", downloadRow),
                groupTitle("Motor de vídeo"),
                settingRow("Motor", "Motor usado para tocar a prévia e a tela do show. A libmpv é o motor de "
                        + "produção; o VLC fica como reserva. A troca vale na próxima abertura do aplicativo.", videoEngine),
                settingRow("Em uso", "Motor carregado nesta sessão do aplicativo.", engineStatus),
                groupTitle("Fontes do YouTube"),
                settingRow("Planos de acesso", "Por qual plano de acesso (acesso padrão, cookies do navegador renovados, "
                        + "outro cliente do YouTube) o Palco resolve os links. O plano que tocou por último vira o "
                        + "preferido e é tentado primeiro nas próximas vezes; um plano recusado pelo servidor de vídeo "
                        + "fica 10 minutos atrás dos outros.", sourceStatus),
                new HBox(resetSourcesButton()),
                groupTitle("Cache local"),
                settingRow("Uso do cache", "O que o Palco já baixou dos vídeos fica em disco (pasta cache, dentro dos dados do "
                        + "aplicativo) e sobrevive ao fechamento: o vídeo abre com o que já está guardado. Os fixados "
                        + "nunca saem do cache por falta de espaço.", cacheStatus),
                settingRow("Modo culto", "Fixa a Fila inteira e guarda cada vídeo por inteiro, em ordem, para a fila "
                        + "tocar sem internet. Vale ao salvar as alterações.", cultoMode),
                settingRow("Tamanho máximo (MB)", "Teto de espaço do cache local. Acima dele sai primeiro o vídeo usado "
                        + "há mais tempo — nunca os fixados nem o que está tocando.", cacheMaxMb),
                settingRow("Pré-carga por item (s)", "Quantos segundos de vídeo são guardados de cada item da Fila "
                        + "quando ele entra. Itens fixados (ou com o modo culto ligado) são guardados por inteiro.",
                        cachePrefetchSeconds),
                new HBox(8, clearCacheButton(), openCacheButton()),
                groupTitle("Diagnóstico"),
                settingRow("Pasta de dados", "Configurações, miniaturas, downloads e logs ficam aqui.", dataDirLabel),
                settingRow("Sessões de mídia", "Estado atual e histórico das sessões de mídia da prévia e do show "
                        + "(resolvendo o link → abrindo o player → tocando → pausada → recuperando → falhou/encerrada). "
                        + "Cada transição também vai para o log estruturado (logs/eventos.jsonl).", mediaSessionsLabel),
                settingRow("Exportar diagnóstico", "Gera um ZIP com o resumo do aplicativo, as sessões de mídia, os "
                        + "últimos eventos e o log — para enviar quando algo der errado. Não inclui cookies nem senhas.",
                        new HBox(8, exportDiagnosticButton(), openDiagnosticsButton())),
                lastDiagnosticLabel,
                new HBox(openFolder)
        );
        mediaSessionsLabel.getStyleClass().add("status-value");
        mediaSessionsLabel.setWrapText(true);
        mediaSessionsLabel.setMaxWidth(460);
        mediaSessionsLabel.setAlignment(Pos.TOP_RIGHT);
        lastDiagnosticLabel.getStyleClass().add("field-hint");
        lastDiagnosticLabel.setWrapText(true);
        lastDiagnosticLabel.setMaxWidth(1000);
        return panel;
    }

    /** Pasta onde os ZIPs de diagnóstico são salvos (dentro dos dados do Palco). */
    private Path diagnosticsDir() {
        return ctx.paths.dataDir().resolve("diagnosticos");
    }

    private Button exportDiagnosticButton() {
        Button export = Ui.button("Exportar diagnóstico", "download", "btn", "btn-primary", "btn-compact");
        export.setMinWidth(javafx.scene.layout.Region.USE_PREF_SIZE);
        Ui.tooltip(export, "Gerar um arquivo ZIP com o resumo, as sessões de mídia, os últimos eventos e o log");
        export.setOnAction(event -> exportDiagnostic());
        return export;
    }

    private Button openDiagnosticsButton() {
        Button open = Ui.button("Abrir pasta", "folder", "btn", "btn-ghost", "btn-compact");
        open.setMinWidth(javafx.scene.layout.Region.USE_PREF_SIZE);
        Ui.tooltip(open, "Abrir no explorador a pasta com os diagnósticos exportados");
        open.setOnAction(event -> host.openPath(diagnosticsDir()));
        return open;
    }

    /**
     * Exporta o diagnóstico (Fase E): ZIP com resumo.txt (ambiente, configurações
     * sem cookies, fila, cache, fontes e sessões de mídia), eventos.jsonl e
     * palco.log. O caminho do arquivo aparece no aviso e fica anotado no painel.
     */
    private void exportDiagnostic() {
        refreshStatus();
        try {
            Path zip = DiagnosticExporter.export(diagnosticsDir(), diagnosticSummary(), Diag.file(), Diag.eventsFile(), null);
            long kb = Math.max(1, Files.size(zip) / 1024);
            Diag.event("diagnostico", "exportado", "arquivo", zip.getFileName().toString(), "kb", kb);
            lastDiagnosticLabel.setText("Último diagnóstico: " + zip + " (" + kb + " KB)");
            host.toast("Diagnóstico salvo em " + zip, ToastType.SUCCESS);
        } catch (IOException | RuntimeException e) {
            Diag.log("diag", "Falha ao exportar o diagnóstico: " + e.getMessage());
            host.toast("Não foi possível exportar o diagnóstico: " + e.getMessage(), ToastType.ERROR);
        }
    }

    /** Linhas do resumo.txt do diagnóstico: ambiente, configurações, fila, cache, fontes e sessões de mídia. */
    private List<String> diagnosticSummary() {
        List<String> lines = new ArrayList<>();
        lines.add("Gerado em: " + LocalDateTime.now().format(DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm:ss")));
        lines.addAll(DiagnosticExporter.environment(ctx.playback.engineDescription(), ytDlpSummary.getText(),
                ffmpegSummary.getText(), quickJsSummary.getText()));
        lines.add("Motor em uso: " + engineStatus.getText());
        lines.add("Pasta de dados: " + ctx.paths.dataDir());
        lines.add("Logs: " + Diag.file() + " · " + Diag.eventsFile());
        lines.add("");
        lines.addAll(DiagnosticExporter.settings(ctx.settings()));
        lines.add("");
        List<br.com.palco.domain.Video> items = ctx.playlist.items();
        int current = ctx.playlist.currentIndex();
        lines.add("Fila: " + items.size() + " vídeo(s)"
                + (current >= 0 && current < items.size() ? ", item atual " + (current + 1) : ""));
        int shown = Math.min(items.size(), 50);
        for (int i = 0; i < shown; i++) {
            br.com.palco.domain.Video v = items.get(i);
            List<String> marks = new ArrayList<>();
            if (v.isLocalFile()) {
                marks.add("arquivo do computador");
            } else if (ctx.downloadStore.isDownloaded(v.id)) {
                marks.add("baixado");
            }
            if (v.pinned) {
                marks.add("fixado");
            }
            lines.add("  " + (i + 1) + ". " + v.id + " — " + v.displayTitle()
                    + (marks.isEmpty() ? "" : " [" + String.join(", ", marks) + "]"));
        }
        if (items.size() > shown) {
            lines.add("  … e mais " + (items.size() - shown) + " vídeo(s)");
        }
        lines.add("");
        br.com.palco.cache.MediaCache.Stats st = ctx.playback.cache().stats();
        lines.add("Cache local: " + cacheMb(st.bytes()) + " de " + cacheMb(st.maxBytes()) + " · " + st.videos()
                + " vídeo(s), " + st.complete() + " completo(s), " + st.pinned() + " fixado(s), " + st.inUse()
                + " em uso agora" + (ctx.playback.cultoMode() ? " · modo culto ligado" : ""));
        lines.add("Fontes do YouTube: " + sourceStatus.getText());
        lines.add("Plugin do navegador: " + pluginStatus.getText());
        lines.add("");
        lines.addAll(ctx.playback.diagnosticLines());
        return lines;
    }

    /** Botão que esquece a saúde dos planos de acesso e volta ao acesso padrão primeiro. */
    private Button resetSourcesButton() {
        Button reset = Ui.button("Recomeçar do acesso padrão", "refresh", "btn", "btn-ghost", "btn-compact");
        reset.setMinWidth(javafx.scene.layout.Region.USE_PREF_SIZE);
        Ui.tooltip(reset, "Esquece qual plano de acesso funcionou ou foi recusado: o acesso padrão volta a ser o primeiro");
        reset.setOnAction(event -> {
            ctx.sourceBroker.health().clear();
            refreshStatus();
            host.toast("Histórico dos planos de acesso apagado: o acesso padrão volta a ser o primeiro.", ToastType.INFO);
        });
        return reset;
    }

    /** Limpa o cache local; os vídeos fixados (e o que está tocando) ficam. */
    private Button clearCacheButton() {
        Button clear = Ui.button("Limpar cache (mantém fixados)", "trash", "btn", "btn-ghost", "btn-compact");
        clear.setMinWidth(javafx.scene.layout.Region.USE_PREF_SIZE);
        Ui.tooltip(clear, "Apaga do cache local o que não está fixado nem tocando agora");
        clear.setOnAction(event -> {
            long freed = ctx.playback.cache().clear(true);
            refreshStatus();
            host.toast(freed > 0
                    ? "Cache local limpo: " + cacheMb(freed) + " liberados (fixados mantidos)."
                    : "Nada para limpar: o cache só tem fixados ou itens em uso.", ToastType.INFO);
        });
        return clear;
    }

    private Button openCacheButton() {
        Button open = Ui.button("Abrir pasta", "folder", "btn", "btn-ghost", "btn-compact");
        open.setMinWidth(javafx.scene.layout.Region.USE_PREF_SIZE);
        open.setOnAction(event -> host.openPath(ctx.playback.cache().dir()));
        return open;
    }

    /** Texto do grupo "Cache local": espaço usado, vídeos, completos, fixados e em uso. */
    private void refreshCacheStatus() {
        br.com.palco.cache.MediaCache.Stats st = ctx.playback.cache().stats();
        StringBuilder text = new StringBuilder();
        if (st.bytes() <= 0) {
            text.append("Vazio — nada guardado ainda");
        } else {
            text.append(cacheMb(st.bytes())).append(" de ").append(cacheMb(st.maxBytes()))
                    .append(" · ").append(st.videos()).append(st.videos() == 1 ? " vídeo" : " vídeos")
                    .append(" (").append(st.complete()).append(" completo").append(st.complete() == 1 ? "" : "s").append(")");
            if (st.pinned() > 0) {
                text.append(" · ").append(st.pinned()).append(" fixado").append(st.pinned() == 1 ? "" : "s");
            }
            if (st.inUse() > 0) {
                text.append(" · ").append(st.inUse()).append(" em uso agora");
            }
        }
        if (ctx.playback.cultoMode()) {
            text.append(" · modo culto ligado");
        }
        cacheStatus.setText(text.toString());
        cacheStatus.getStyleClass().removeAll("ok", "warn", "error");
        cacheStatus.getStyleClass().add(st.bytes() > st.maxBytes() ? "warn" : "ok");
    }

    private static String cacheMb(long bytes) {
        if (bytes >= 1024L * 1024L * 1024L) {
            return String.format(java.util.Locale.forLanguageTag("pt-BR"), "%.1f GB", bytes / (1024.0 * 1024.0 * 1024.0));
        }
        return Math.round(bytes / (1024.0 * 1024.0)) + " MB";
    }

    /** Texto do grupo "Fontes do YouTube": plano preferido (grudado) e planos de castigo. */
    private void refreshSourceStatus() {
        br.com.palco.media.source.SourceHealthStore health = ctx.sourceBroker.health();
        String sticky = health.sticky();
        StringBuilder text = new StringBuilder(sticky == null || sticky.isBlank()
                ? "Acesso padrão primeiro (nenhum plano preferido ainda)"
                : "Preferido: " + sourcePlanLabel(sticky));
        java.util.List<String> blocked = new java.util.ArrayList<>();
        for (String slug : health.snapshot().keySet()) {
            if (health.blocked(slug)) {
                blocked.add(sourcePlanLabel(slug));
            }
        }
        if (!blocked.isEmpty()) {
            text.append(" · de castigo por 10 min: ").append(String.join(", ", blocked));
        }
        sourceStatus.setText(text.toString());
        sourceStatus.getStyleClass().removeAll("ok", "warn", "error");
        sourceStatus.getStyleClass().add(blocked.isEmpty() ? "ok" : "warn");
    }

    private static String sourcePlanLabel(String slug) {
        for (br.com.palco.media.AccessPlan plan : br.com.palco.media.source.SourceBroker.allPlans()) {
            if (br.com.palco.media.source.SourceBroker.slugOf(plan).equals(slug)) {
                return br.com.palco.media.source.SourceBroker.labelOf(plan);
            }
        }
        return slug;
    }

    /** Título de grupo dentro de um painel da Administração (ex.: Busca, Downloads, Diagnóstico). */
    private static Label groupTitle(String text) {
        Label label = new Label(text.toUpperCase(java.util.Locale.ROOT));
        label.getStyleClass().add("setting-group");
        return label;
    }

    private HBox buildFooter() {
        Button save = Ui.button("Salvar alterações", "check", "btn", "btn-primary");
        save.setOnAction(event -> save());
        Button discard = Ui.button("Descartar", "refresh", "btn", "btn-ghost");
        discard.setOnAction(event -> {
            loadFromSettings();
            host.toast("Alterações não salvas foram descartadas.", ToastType.INFO);
        });
        Button defaults = Ui.button("Restaurar padrões", "sliders", "btn", "btn-ghost");
        defaults.setOnAction(event -> {
            AppSettings defaultsSettings = new AppSettings();
            defaultsSettings.validate();
            applyToControls(defaultsSettings);
            host.toast("Padrões carregados. Clique em Salvar alterações para aplicar.", ToastType.INFO);
        });
        Label note = new Label("As configurações são salvas em " + ctx.paths.settingsFile());
        note.getStyleClass().add("field-hint");
        note.setWrapText(true);
        HBox.setHgrow(note, Priority.ALWAYS);
        HBox footer = new HBox(9, save, discard, defaults, note);
        footer.setAlignment(Pos.CENTER_LEFT);
        footer.getStyleClass().add("admin-footer");
        return footer;
    }

    private VBox panel(String title, String subtitle, Node... content) {
        Label titleLabel = new Label(title);
        titleLabel.getStyleClass().add("panel-title");
        Label subtitleLabel = new Label(subtitle);
        subtitleLabel.getStyleClass().add("panel-subtitle");
        subtitleLabel.setWrapText(true);
        VBox panel = new VBox(11);
        panel.getStyleClass().add("panel");
        panel.getChildren().addAll(titleLabel, subtitleLabel);
        panel.getChildren().addAll(content);
        return panel;
    }

    private HBox settingRow(String title, String description, Node control) {
        Label titleLabel = new Label(title);
        titleLabel.getStyleClass().add("setting-title");
        Label descLabel = new Label(description);
        descLabel.getStyleClass().add("setting-desc");
        descLabel.setWrapText(true);
        VBox texts = new VBox(2, titleLabel, descLabel);
        texts.setMaxWidth(640);
        HBox.setHgrow(texts, Priority.ALWAYS);
        HBox row = new HBox(16, texts, control);
        row.setAlignment(Pos.CENTER_LEFT);
        row.getStyleClass().add("setting-row");
        if (control instanceof HBox box && !box.getStyleClass().contains("slider-value")) {
            box.setAlignment(Pos.CENTER_RIGHT);
        }
        if (control instanceof ToggleSwitch || control instanceof ComboBox || control instanceof Spinner) {
            control.setStyle(control.getStyle() + ";");
        }
        return row;
    }

    // ------------------------------------------------------------- dados

    private void loadFromSettings() {
        applyToControls(ctx.settings());
        refreshStatus();
    }

    private void applyToControls(AppSettings s) {
        loading = true;
        try {
            refreshScreens();
            selectClamped(operatorScreen, s.operatorScreen);
            selectClamped(showScreen, s.showScreen);
            operatorMaximized.setSelected(s.operatorMaximized);
            showAlwaysOnTop.setSelected(s.showAlwaysOnTop);
            showCloseAtEnd.setSelected(s.showCloseAtQueueEnd);
            showHideCursor.setSelected(s.showHideCursor);
            showMirrorFrameExact.setSelected(s.showMirrorFrameExact);
            autoAdvance.setSelected(s.autoAdvance);
            quality.getSelectionModel().select(qualityIndex(s.maxHeight));
            showVolume.setValue(s.showVolume);
            showVolumeValue.setText(Math.round(s.showVolume) + "%");
            showIdleImage = s.showIdleImage == null ? "" : s.showIdleImage;
            refreshIdleImageName();
            searchLimit.getValueFactory().setValue(s.searchLimit);
            fadeOutMs.getValueFactory().setValue(s.fadeOutMs);
            showStopFadeMs.getValueFactory().setValue(s.showStopFadeMs);
            downloadDir.setText(s.downloadDir);
            pluginEnabled.setSelected(s.pluginEnabled);
            pluginPort.setText(String.valueOf(s.pluginPort));
            videoEngine.getSelectionModel().select(engineIndex(s.videoEngine));
            cultoMode.setSelected(s.cultoMode);
            cacheMaxMb.getValueFactory().setValue(s.cacheMaxMb);
            cachePrefetchSeconds.getValueFactory().setValue(s.cachePrefetchSeconds);
        } finally {
            loading = false;
        }
    }

    private AppSettings collect() {
        AppSettings current = ctx.settings();
        AppSettings s = new AppSettings();
        s.operatorScreen = operatorScreen.getValue() == null ? 0 : operatorScreen.getValue().index();
        s.showScreen = showScreen.getValue() == null ? 0 : showScreen.getValue().index();
        s.operatorMaximized = operatorMaximized.isSelected();
        s.showAlwaysOnTop = showAlwaysOnTop.isSelected();
        s.showCloseAtQueueEnd = showCloseAtEnd.isSelected();
        s.showHideCursor = showHideCursor.isSelected();
        s.showMirrorFrameExact = showMirrorFrameExact.isSelected();
        s.autoAdvance = autoAdvance.isSelected();
        s.showVolume = (int) Math.round(showVolume.getValue());
        s.showIdleImage = showIdleImage == null ? "" : showIdleImage.trim();
        s.previewVolume = current.previewVolume;
        s.maxHeight = qualityHeight(quality.getSelectionModel().getSelectedIndex());
        s.searchLimit = searchLimit.getValue();
        s.fadeOutMs = fadeOutMs.getValue();
        s.showStopFadeMs = showStopFadeMs.getValue();
        // O caminho do yt-dlp não é mais editado aqui (fica no painel de binários).
        s.ytDlpPath = current.ytDlpPath;
        // Os cookies do YouTube são automáticos (arquivo próprio do Palco, exportado do
        // navegador padrão): nada para o operador ajustar aqui.
        s.cookiesFromBrowser = current.cookiesFromBrowser;
        s.cookiesFile = current.cookiesFile;
        s.downloadDir = downloadDir.getText() == null ? "" : downloadDir.getText().trim();
        s.pluginEnabled = pluginEnabled.isSelected();
        s.pluginPort = parsePort(pluginPort.getText(), current.pluginPort);
        s.videoEngine = engineValue(videoEngine.getSelectionModel().getSelectedIndex());
        s.cultoMode = cultoMode.isSelected();
        s.cacheMaxMb = cacheMaxMb.getValue();
        s.cachePrefetchSeconds = cachePrefetchSeconds.getValue();
        s.validate();
        return s;
    }

    private static int parsePort(String text, int fallback) {
        try {
            int value = Integer.parseInt(text == null ? "" : text.trim());
            return Math.max(1024, Math.min(65535, value));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private void save() {
        AppSettings before = ctx.settings().copy();
        AppSettings updated = collect();
        ctx.saveSettings(updated);
        refreshStatus();
        host.toast("Configurações salvas.", ToastType.SUCCESS);
        if (before.operatorScreen != updated.operatorScreen) {
            host.toast("O monitor da tela do operador será aplicado na próxima abertura do aplicativo.", ToastType.INFO);
        }
        if (!java.util.Objects.equals(before.videoEngine, updated.videoEngine)) {
            host.toast("O motor de vídeo será aplicado na próxima abertura do aplicativo.", ToastType.INFO);
        }
        if (before.cultoMode != updated.cultoMode) {
            host.toast(updated.cultoMode
                    ? "Modo culto ligado: a Fila inteira será guardada no cache local, em ordem, para tocar sem internet."
                    : "Modo culto desligado: os itens da Fila que não estão fixados voltam a poder sair do cache.", ToastType.INFO);
        }
    }

    public void onShown() {
        refreshScreens();
        refreshStatus();
        refreshBinaries();
        Thread.ofVirtual().name("palco-admin-refresh").start(() -> {
            ctx.ytDlp.probe();
            Platform.runLater(() -> {
                refreshStatus();
                refreshBinaries();
            });
        });
    }

    private void refreshStatus() {
        if (!Platform.isFxApplicationThread()) {
            Platform.runLater(this::refreshStatus);
            return;
        }

        if (ctx.playback.engineAvailable()) {
            boolean mpv = ctx.playback.engineKind() == br.com.palco.media.engine.PlaybackEngines.Kind.MPV;
            String text = ctx.playback.engineDescription() + (mpv
                    ? " · motor de produção, pronto para prévia e tela do show"
                    : " · motor de reserva, pronto para prévia e tela do show");
            if (!mpv && !br.com.palco.media.engine.mpv.MpvNative.available()) {
                text += " · libmpv não encontrada neste computador";
            }
            engineStatus.setText(text);
            engineStatus.getStyleClass().removeAll("ok", "warn", "error");
            engineStatus.getStyleClass().add("ok");
        } else {
            engineStatus.setText(ctx.playback.engineError());
            engineStatus.getStyleClass().removeAll("ok", "warn", "error");
            engineStatus.getStyleClass().add("error");
        }
        dataDirLabel.setText(ctx.paths.dataDir().toString());
        refreshMediaSessions();
        refreshSourceStatus();
        refreshCacheStatus();

        pluginStatus.getStyleClass().removeAll("ok", "warn", "error");
        if (!ctx.settings().pluginEnabled) {
            pluginStatus.setText("Desativado nas configurações — o plugin do navegador não consegue falar com o Palco.");
            pluginStatus.getStyleClass().add("warn");
        } else if (ctx.apiServer.running()) {
            pluginStatus.setText("Ativo em http://127.0.0.1:" + ctx.apiServer.port()
                    + " · pronto para receber vídeos do plugin do navegador");
            pluginStatus.getStyleClass().add("ok");
        } else {
            String reason = ctx.apiServer.lastError();
            pluginStatus.setText("Não foi possível abrir a porta local"
                    + (reason == null || reason.isBlank() ? "." : ": " + reason));
            pluginStatus.getStyleClass().add("error");
        }
    }

    /** Texto do grupo "Diagnóstico": resumo das sessões de mídia da prévia e do show. */
    private void refreshMediaSessions() {
        MediaSession preview = ctx.playback.previewMediaSession();
        MediaSession show = ctx.playback.showMediaSession();
        List<String> parts = new ArrayList<>();
        if (preview != null) {
            parts.add("Prévia: " + preview.summary());
        }
        if (show != null && show != preview) {
            parts.add("Show: " + show.summary());
        }
        mediaSessionsLabel.setText(parts.isEmpty()
                ? "Nenhuma sessão de mídia aberta ainda"
                : String.join("\n", parts));
    }

    private static int engineIndex(String value) {
        String v = value == null ? "auto" : value.trim().toLowerCase(java.util.Locale.ROOT);
        return switch (v) {
            case "mpv" -> 1;
            case "vlc" -> 2;
            default -> 0;
        };
    }

    private static String engineValue(int index) {
        return switch (index) {
            case 1 -> "mpv";
            case 2 -> "vlc";
            default -> "auto";
        };
    }

    private static int qualityIndex(int maxHeight) {
        return switch (maxHeight) {
            case 720 -> 0;
            case 1440 -> 2;
            case 2160 -> 3;
            default -> 1;
        };
    }

    private static int qualityHeight(int index) {
        return switch (index) {
            case 0 -> 720;
            case 2 -> 1440;
            case 3 -> 2160;
            default -> 1080;
        };
    }
}
