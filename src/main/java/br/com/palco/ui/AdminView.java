package br.com.palco.ui;

import br.com.palco.AppContext;
import br.com.palco.core.AppSettings;
import br.com.palco.domain.ScreenOption;
import br.com.palco.tools.BinaryManager;
import br.com.palco.ytdlp.YtDlpUpdater;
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

import java.nio.file.Path;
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
    private final Spinner<Integer> searchLimit = new Spinner<>();
    private final Spinner<Integer> fadeOutMs = new Spinner<>();
    private final Spinner<Integer> showStopFadeMs = new Spinner<>();
    private final TextField ytDlpPath = new TextField();
    private final TextField cookiesBrowser = new TextField();
    private final TextField cookiesFile = new TextField();
    private final TextField downloadDir = new TextField();
    private final ToggleSwitch pluginEnabled = new ToggleSwitch();
    private final TextField pluginPort = new TextField();
    private final Label pluginStatus = new Label();
    private final Label ytDlpStatus = new Label();
    private final Label ytDlpLatest = new Label("Consulte a última versão publicada do yt-dlp.");
    private final Button ytDlpCheck = Ui.button("Verificar", "refresh", "btn", "btn-ghost", "btn-compact");
    private final Button ytDlpUpdate = Ui.button("Atualizar yt-dlp", "download", "btn", "btn-soft", "btn-compact");
    private final YtDlpUpdater ytDlpUpdater;
    private final BinaryManager binaries;
    private final Label ytDlpSummary = new Label("—");
    private final Label quickJsSummary = new Label("—");
    private final Label ffmpegSummary = new Label("—");
    private final Label vlcStatus = new Label();
    private final Label dataDirLabel = new Label();

    private boolean loading;
    private volatile String latestYtDlp;
    private volatile boolean updatingYtDlp;

    public AdminView(AppContext ctx, MainWindow host) {
        this.ctx = ctx;
        this.host = host;
        this.ytDlpUpdater = new YtDlpUpdater(ctx.paths, ctx::settings);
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

        for (TextField field : new TextField[]{ytDlpPath, cookiesBrowser, cookiesFile, downloadDir}) {
            field.getStyleClass().add("palco-field");
            field.setPrefHeight(36);
        }
        ytDlpPath.setPromptText("Automático (bin/yt-dlp.exe, PATH ou módulo Python)");
        cookiesBrowser.setPromptText("ex.: chrome, firefox, edge, brave (vazio = desativado)");
        cookiesFile.setPromptText("Caminho de um arquivo cookies.txt (opcional)");
        downloadDir.setPromptText("Padrão: pasta de dados do Palco");
        HBox.setHgrow(ytDlpPath, Priority.ALWAYS);
        HBox.setHgrow(cookiesFile, Priority.ALWAYS);
        HBox.setHgrow(downloadDir, Priority.ALWAYS);

        ytDlpStatus.getStyleClass().add("status-value");
        ytDlpStatus.setWrapText(true);
        vlcStatus.getStyleClass().add("status-value");
        vlcStatus.setWrapText(true);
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
                        new HBox(10, showVolume, showVolumeValue))
        );
        showVolumeValue.getStyleClass().add("slider-value");
        return panel;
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
                                + "(0 fecha na hora). Padrão: 700 (0,7 s). O Esc continua sem fechar o show.",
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
        VBox panel = panel("Busca e dependências",
                "O Palco usa yt-dlp para buscar, resolver e baixar vídeos, e VLC para reproduzir. No pacote do Windows tudo já vem incluído.");

        Button test = Ui.button("Testar yt-dlp", "refresh", "btn", "btn-ghost", "btn-compact");
        test.setOnAction(event -> {
            ytDlpStatus.setText("Testando yt-dlp...");
            Thread.ofVirtual().name("palco-ytdlp-test").start(() -> {
                ctx.ytDlp.probe();
                Platform.runLater(this::refreshStatus);
            });
        });
        ytDlpLatest.getStyleClass().add("status-value");
        ytDlpLatest.setWrapText(true);
        ytDlpCheck.setMinWidth(javafx.scene.layout.Region.USE_PREF_SIZE);
        ytDlpCheck.setOnAction(event -> checkYtDlpLatest());
        Ui.tooltip(ytDlpCheck, "Consultar no GitHub qual é a última versão publicada do yt-dlp");
        ytDlpUpdate.setMinWidth(javafx.scene.layout.Region.USE_PREF_SIZE);
        ytDlpUpdate.setDisable(true);
        ytDlpUpdate.setOnAction(event -> updateYtDlp());
        Ui.tooltip(ytDlpUpdate, "Baixar e instalar a última versão do yt-dlp, que é quem acompanha as mudanças do YouTube");
        HBox ytdlpUpdateRow = new HBox(8, ytDlpLatest, ytDlpCheck, ytDlpUpdate);
        ytdlpUpdateRow.setAlignment(Pos.CENTER_LEFT);
        HBox.setHgrow(ytDlpLatest, Priority.ALWAYS);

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

        HBox ytdlpRow = new HBox(8, ytDlpPath, test);
        ytdlpRow.setAlignment(Pos.CENTER_LEFT);
        HBox.setHgrow(ytDlpPath, Priority.ALWAYS);

        Button openFolder = Ui.button("Abrir pasta de dados", "folder", "btn", "btn-ghost", "btn-compact");
        openFolder.setOnAction(event -> host.openPath(ctx.paths.dataDir()));

        panel.getChildren().addAll(
                groupTitle("Busca"),
                settingRow("Resultados por página", "Quantidade de vídeos em cada página da busca (4 a 50).", searchLimit),
                groupTitle("yt-dlp (busca, resolução e download)"),
                settingRow("Caminho do yt-dlp", "Deixe vazio para usar automaticamente o binário incluído no pacote, o PATH ou o módulo Python.", ytdlpRow),
                settingRow("Status do yt-dlp", "Versão e caminho em uso pelo aplicativo.", ytDlpStatus),
                settingRow("Atualizar yt-dlp", "O yt-dlp é a peça que se adapta às mudanças do YouTube. "
                        + "Veja a versão em uso e a última publicada e atualize com um clique.", ytdlpUpdateRow),
                groupTitle("Cookies e verificação do YouTube"),
                settingRow("Cookies do navegador", "Se o YouTube pedir verificação anti-bot, informe o navegador (ex.: chrome, firefox, edge). "
                        + "Em branco, o Palco usa automaticamente o navegador padrão do computador quando o YouTube pedir.", cookiesBrowser),
                settingRow("Arquivo de cookies", "Alternativa ao navegador: caminho de um cookies.txt exportado.", cookiesFile),
                groupTitle("Downloads"),
                settingRow("Pasta de downloads", "Onde os vídeos baixados são salvos. Dentro dela o Palco cria uma pasta "
                        + "com a data do dia (ex.: 2026-12-25): os vídeos baixados no mesmo dia ficam juntos. "
                        + "Vazio usa a pasta de dados do Palco.", downloadRow),
                groupTitle("Diagnóstico"),
                settingRow("Status do VLC", "Player nativo usado na prévia e na tela do show.", vlcStatus),
                settingRow("Pasta de dados", "Configurações, miniaturas, downloads e logs ficam aqui.", dataDirLabel),
                new HBox(openFolder)
        );
        return panel;
    }

    /** Título de grupo dentro de um painel da Administração (ex.: Busca, yt-dlp, Cookies, Downloads). */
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
            searchLimit.getValueFactory().setValue(s.searchLimit);
            fadeOutMs.getValueFactory().setValue(s.fadeOutMs);
            showStopFadeMs.getValueFactory().setValue(s.showStopFadeMs);
            ytDlpPath.setText(s.ytDlpPath);
            cookiesBrowser.setText(s.cookiesFromBrowser);
            cookiesFile.setText(s.cookiesFile);
            downloadDir.setText(s.downloadDir);
            pluginEnabled.setSelected(s.pluginEnabled);
            pluginPort.setText(String.valueOf(s.pluginPort));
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
        s.previewVolume = current.previewVolume;
        s.maxHeight = qualityHeight(quality.getSelectionModel().getSelectedIndex());
        s.searchLimit = searchLimit.getValue();
        s.fadeOutMs = fadeOutMs.getValue();
        s.showStopFadeMs = showStopFadeMs.getValue();
        s.ytDlpPath = ytDlpPath.getText() == null ? "" : ytDlpPath.getText().trim();
        s.cookiesFromBrowser = cookiesBrowser.getText() == null ? "" : cookiesBrowser.getText().trim();
        s.cookiesFile = cookiesFile.getText() == null ? "" : cookiesFile.getText().trim();
        s.downloadDir = downloadDir.getText() == null ? "" : downloadDir.getText().trim();
        s.pluginEnabled = pluginEnabled.isSelected();
        s.pluginPort = parsePort(pluginPort.getText(), current.pluginPort);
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
        if (before.ytDlpPath == null ? updated.ytDlpPath != null : !before.ytDlpPath.equals(updated.ytDlpPath)) {
            ctx.ytDlp.probe();
            refreshStatus();
            refreshBinaries();
        }
    }

    public void onShown() {
        refreshScreens();
        refreshStatus();
        checkYtDlpLatest();
        refreshBinaries();
        Thread.ofVirtual().name("palco-admin-refresh").start(() -> {
            ctx.ytDlp.probe();
            Platform.runLater(() -> {
                refreshStatus();
                refreshBinaries();
            });
        });
    }

    /** Consulta no GitHub a última versão publicada do yt-dlp (em segundo plano). */
    private void checkYtDlpLatest() {
        if (updatingYtDlp) {
            return;
        }
        ytDlpLatest.getStyleClass().removeAll("ok", "warn", "error");
        ytDlpLatest.setText("Consultando a última versão publicada do yt-dlp...");
        ytDlpCheck.setDisable(true);
        Thread.ofVirtual().name("palco-ytdlp-latest").start(() -> {
            try {
                String latest = ytDlpUpdater.latestVersion().orElse(null);
                Platform.runLater(() -> {
                    ytDlpCheck.setDisable(false);
                    showLatestYtDlp(latest);
                });
            } catch (Exception e) {
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                Platform.runLater(() -> {
                    ytDlpCheck.setDisable(false);
                    latestYtDlp = null;
                    ytDlpUpdate.setDisable(true);
                    setStatusStyle(ytDlpLatest, "warn");
                    ytDlpLatest.setText("Não foi possível consultar o GitHub. Verifique a conexão com a internet e tente de novo.");
                });
            }
        });
    }

    private void showLatestYtDlp(String latest) {
        latestYtDlp = latest;
        String current = ctx.ytDlp.version();
        if (latest == null || latest.isBlank()) {
            setStatusStyle(ytDlpLatest, "warn");
            ytDlpLatest.setText("Não foi possível descobrir a última versão publicada do yt-dlp.");
            ytDlpUpdate.setDisable(true);
        } else if (current == null || current.isBlank()) {
            setStatusStyle(ytDlpLatest, "warn");
            ytDlpLatest.setText("Última versão publicada: v" + latest + " · yt-dlp não localizado neste computador.");
            ytDlpUpdate.setDisable(false);
        } else if (YtDlpUpdater.isNewer(latest, current)) {
            setStatusStyle(ytDlpLatest, "warn");
            ytDlpLatest.setText("Atualização disponível: v" + latest + " (em uso: v" + current + ")");
            ytDlpUpdate.setDisable(false);
        } else if (YtDlpUpdater.isNewer(current, latest)) {
            setStatusStyle(ytDlpLatest, "ok");
            ytDlpLatest.setText("Em uso: v" + current + " · última publicada no GitHub: v" + latest
                    + " (a versão em uso já é mais recente).");
            ytDlpUpdate.setDisable(true);
        } else {
            setStatusStyle(ytDlpLatest, "ok");
            ytDlpLatest.setText("Você está com a última versão do yt-dlp (v" + current + ").");
            ytDlpUpdate.setDisable(true);
        }
    }

    private void setStatusStyle(Label label, String style) {
        label.getStyleClass().removeAll("ok", "warn", "error");
        label.getStyleClass().add(style);
    }

    /** Baixa e instala a última versão do yt-dlp, validando antes de substituir o binário atual. */
    private void updateYtDlp() {
        String version = latestYtDlp;
        if (updatingYtDlp || version == null || version.isBlank()) {
            return;
        }
        updatingYtDlp = true;
        ytDlpCheck.setDisable(true);
        ytDlpUpdate.setDisable(true);
        setStatusStyle(ytDlpLatest, "warn");
        ytDlpLatest.setText("Baixando yt-dlp v" + version + "...");
        Thread.ofVirtual().name("palco-ytdlp-update").start(() -> {
            try {
                Path installed = ytDlpUpdater.install(version,
                        message -> Platform.runLater(() -> ytDlpLatest.setText(message)));
                ctx.ytDlp.probe();
                Platform.runLater(() -> {
                    updatingYtDlp = false;
                    ytDlpCheck.setDisable(false);
                    refreshStatus();
                    setStatusStyle(ytDlpLatest, "ok");
                    ytDlpLatest.setText("yt-dlp atualizado para v" + version + " · " + installed);
                    ytDlpUpdate.setDisable(true);
                    host.toast("yt-dlp atualizado para v" + version + ".", ToastType.SUCCESS);
                });
            } catch (Exception e) {
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                String reason = e.getMessage() == null ? e.toString() : e.getMessage();
                Platform.runLater(() -> {
                    updatingYtDlp = false;
                    ytDlpCheck.setDisable(false);
                    setStatusStyle(ytDlpLatest, "error");
                    ytDlpLatest.setText("Falha ao atualizar o yt-dlp: " + reason);
                    ytDlpUpdate.setDisable(latestYtDlp == null);
                    host.toast("Não foi possível atualizar o yt-dlp.", ToastType.ERROR);
                });
            }
        });
    }

    private void refreshStatus() {
        if (!Platform.isFxApplicationThread()) {
            Platform.runLater(this::refreshStatus);
            return;
        }

        ytDlpStatus.setText(ctx.ytDlp.description());
        ytDlpStatus.getStyleClass().removeAll("ok", "warn", "error");
        ytDlpStatus.getStyleClass().add(ctx.ytDlp.isAvailable() ? "ok" : "warn");

        if (ctx.playback.vlcAvailable()) {
            vlcStatus.setText("VLC conectado · player pronto para prévia e tela do show");
            vlcStatus.getStyleClass().removeAll("ok", "warn", "error");
            vlcStatus.getStyleClass().add("ok");
        } else {
            vlcStatus.setText(ctx.playback.vlcError());
            vlcStatus.getStyleClass().removeAll("ok", "warn", "error");
            vlcStatus.getStyleClass().add("error");
        }
        dataDirLabel.setText(ctx.paths.dataDir().toString());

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
