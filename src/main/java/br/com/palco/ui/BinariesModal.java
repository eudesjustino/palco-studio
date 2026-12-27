package br.com.palco.ui;

import br.com.palco.AppContext;
import br.com.palco.core.Net;
import br.com.palco.tools.BinaryManager;
import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Button;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Modal da Administração para gerenciar os binários externos do Palco:
 * yt-dlp, QuickJS e ffmpeg. Para cada um mostra a pasta, a versão em uso e a
 * situação, com o botão “Atualizar” (consulta a última versão publicada, baixa
 * com novas tentativas automáticas, valida e só então substitui o binário) e o
 * botão “Versões...”, que lista as versões publicadas para o operador escolher
 * uma delas (a primeira é a última) e instalar. “Abrir pasta” mostra onde o
 * arquivo está; a pasta e a versão são relidas sozinhas ao abrir o modal e
 * depois de cada ação (por isso não há um botão só para reler).
 */
public final class BinariesModal extends VBox {
    private final AppContext ctx;
    private final MainWindow host;
    private final BinaryManager binaries;
    private final Runnable onChanged;
    private final List<BinaryCard> cards = new ArrayList<>();

    public BinariesModal(AppContext ctx, MainWindow host, Runnable onChanged) {
        this.ctx = ctx;
        this.host = host;
        this.onChanged = onChanged == null ? () -> { } : onChanged;
        this.binaries = new BinaryManager(ctx.paths, ctx::settings, ctx.ytDlp);

        getStyleClass().add("dialog-root");
        setPrefWidth(780);
        setMaxWidth(780);
        setSpacing(12);

        Label title = new Label("Binários do aplicativo");
        title.getStyleClass().add("dialog-title");
        Label subtitle = new Label("Ferramentas externas que o Palco usa para buscar, tocar e baixar vídeos. "
                + "Veja a pasta e a versão de cada uma e atualize com um clique (“Atualizar” vai para a última "
                + "versão; “Versões...” lista as publicadas para você escolher uma). O download tem novas tentativas "
                + "automáticas e o arquivo só substitui o atual depois de validado.");
        subtitle.getStyleClass().add("dialog-subtitle");
        subtitle.setWrapText(true);

        VBox list = new VBox(12);
        list.setPadding(new Insets(2, 4, 2, 0));
        for (String id : List.of(BinaryManager.YTDLP, BinaryManager.QUICKJS, BinaryManager.FFMPEG)) {
            BinaryCard card = new BinaryCard(id);
            cards.add(card);
            list.getChildren().add(card.node);
        }
        ScrollPane scroll = new ScrollPane(list);
        scroll.setFitToWidth(true);
        scroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
        scroll.getStyleClass().add("scroll-transparent");
        scroll.setMinHeight(160);
        scroll.setMaxHeight(Region.USE_PREF_SIZE);
        VBox.setVgrow(scroll, Priority.ALWAYS);

        Label hint = new Label("As atualizações são baixadas da internet (GitHub, gyan.dev e BtbN) para a pasta bin do "
                + "aplicativo. O QuickJS também vai embutido no instalador e pode ser reinstalado sem internet. "
                + "No Windows, “Atualizar” baixa o ffmpeg do gyan.dev e a lista de versões vem dos builds do BtbN.");
        hint.getStyleClass().add("field-hint");
        hint.setWrapText(true);
        HBox.setHgrow(hint, Priority.ALWAYS);
        Button close = Ui.button("Fechar", null, "btn", "btn-primary");
        close.setMinWidth(Region.USE_PREF_SIZE);
        close.setDefaultButton(true);
        close.setOnAction(event -> host.hideModal());
        HBox footer = new HBox(12, hint, close);
        footer.setAlignment(Pos.CENTER_LEFT);
        footer.getStyleClass().add("dialog-actions");

        getChildren().addAll(title, subtitle, scroll, footer);

        for (BinaryCard card : cards) {
            card.refresh();
        }
    }

    /** Um cartão por binário: nome, situação, pasta, versão e ações. */
    private final class BinaryCard {
        private final String id;
        private final VBox node = new VBox(9);
        private final Label statusPill = new Label();
        private final Label versionValue = new Label("—");
        private final Label directoryValue = new Label("—");
        private final Label feedback = new Label();
        private final Button update;
        private final Button versions;
        private final Button openFolder;
        private final ComboBox<BinaryManager.VersionOption> versionBox = new ComboBox<>();
        private final Button installVersion;
        private final HBox versionPicker;

        private boolean busy;
        private String lastMessage;
        private String lastStyle = "ok";
        private String currentDirectory = "";

        BinaryCard(String id) {
            this.id = id;
            node.getStyleClass().add("binary-card");

            StackPane iconBox = new StackPane(Icons.icon(iconName(), 18, "#FF8B7E"));
            iconBox.getStyleClass().add("binary-icon");
            Label name = new Label(displayName());
            name.getStyleClass().add("binary-name");
            Label role = new Label(role());
            role.getStyleClass().add("binary-role");
            role.setWrapText(true);
            VBox titles = new VBox(1, name, role);
            titles.setMaxWidth(430);
            HBox.setHgrow(titles, Priority.ALWAYS);
            statusPill.getStyleClass().add("binary-pill");
            HBox header = new HBox(12, iconBox, titles, statusPill);
            header.setAlignment(Pos.CENTER_LEFT);

            directoryValue.getStyleClass().add("binary-value");
            directoryValue.setWrapText(true);
            directoryValue.setMaxWidth(Double.MAX_VALUE);
            HBox.setHgrow(directoryValue, Priority.ALWAYS);
            HBox directoryRow = new HBox(8, key("Pasta"), directoryValue);
            directoryRow.setAlignment(Pos.TOP_LEFT);

            versionValue.getStyleClass().add("binary-value");
            HBox versionRow = new HBox(8, key("Versão"), versionValue);
            versionRow.setAlignment(Pos.CENTER_LEFT);

            feedback.getStyleClass().add("status-value");
            feedback.setWrapText(true);
            feedback.setMaxWidth(Double.MAX_VALUE);

            update = Ui.button("Atualizar", "download", "btn", "btn-soft", "btn-compact");
            update.setMinWidth(Region.USE_PREF_SIZE);
            update.setOnAction(event -> runUpdate());
            Ui.tooltip(update, "Consultar a última versão publicada, baixar com novas tentativas automáticas, validar e instalar");

            versions = Ui.button("Versões...", "queue", "btn", "btn-ghost", "btn-compact");
            versions.setMinWidth(Region.USE_PREF_SIZE);
            versions.setOnAction(event -> loadVersions());
            Ui.tooltip(versions, "Listar as versões publicadas (da mais nova para a mais antiga) e instalar a que você escolher");

            openFolder = Ui.button("Abrir pasta", "folder", "btn", "btn-ghost", "btn-compact");
            openFolder.setMinWidth(Region.USE_PREF_SIZE);
            openFolder.setOnAction(event -> {
                Path dir = currentDirectory.isBlank() ? null : Path.of(currentDirectory);
                if (dir != null && Files.isDirectory(dir)) {
                    host.openPath(dir);
                } else {
                    host.toast("A pasta deste binário ainda não existe.", ToastType.INFO);
                }
            });

            HBox actions = new HBox(8, update, versions, openFolder);
            actions.setAlignment(Pos.CENTER_LEFT);

            versionBox.setPromptText("Escolha uma versão");
            versionBox.setPrefWidth(330);
            versionBox.setMaxWidth(330);
            versionBox.setVisibleRowCount(8);
            versionBox.setDisable(true);
            Ui.tooltip(versionBox, "Versões publicadas, da mais nova para a mais antiga (a primeira é a última)");
            installVersion = Ui.button("Instalar versão", "download", "btn", "btn-soft", "btn-compact");
            installVersion.setMinWidth(Region.USE_PREF_SIZE);
            installVersion.setDisable(true);
            installVersion.setOnAction(event -> runInstallVersion());
            Ui.tooltip(installVersion, "Baixar a versão escolhida, validar e substituir a atual");
            versionBox.valueProperty().addListener((obs, old, value) -> installVersion.setDisable(value == null || busy));
            versionPicker = new HBox(8, versionBox, installVersion);
            versionPicker.setAlignment(Pos.CENTER_LEFT);
            versionPicker.setVisible(false);
            versionPicker.setManaged(false);

            node.getChildren().addAll(header, directoryRow, versionPicker, feedback, actions);
        }

        private String displayName() {
            return switch (id) {
                case BinaryManager.QUICKJS -> "QuickJS";
                case BinaryManager.FFMPEG -> "ffmpeg";
                default -> "yt-dlp";
            };
        }

        private String iconName() {
            return switch (id) {
                case BinaryManager.QUICKJS -> "sparkles";
                case BinaryManager.FFMPEG -> "film";
                default -> "download";
            };
        }

        private String role() {
            return switch (id) {
                case BinaryManager.QUICKJS -> "Runtime de JavaScript que libera os formatos do YouTube (vem embutido no aplicativo)";
                case BinaryManager.FFMPEG -> "Junta vídeo e áudio nos downloads (1080p, 4K) — opcional para tocar";
                default -> "Busca, resolução e download dos vídeos do YouTube";
            };
        }

        private Label key(String text) {
            Label label = new Label(text);
            label.getStyleClass().add("binary-key");
            return label;
        }

        /** Relê pasta, versão e situação em segundo plano (executa --version). */
        void refresh() {
            Thread.ofVirtual().name("palco-bin-" + id).start(() -> {
                BinaryManager.Binary info;
                try {
                    info = switch (id) {
                        case BinaryManager.QUICKJS -> binaries.quickJs();
                        case BinaryManager.FFMPEG -> binaries.ffmpeg();
                        default -> binaries.ytDlp();
                    };
                } catch (RuntimeException e) {
                    info = null;
                }
                BinaryManager.Binary result = info;
                Platform.runLater(() -> apply(result));
            });
        }

        private void apply(BinaryManager.Binary info) {
            if (info == null) {
                statusPill.getStyleClass().removeAll("ok", "warn");
                statusPill.getStyleClass().add("warn");
                statusPill.setText("Indisponível");
                return;
            }
            statusPill.getStyleClass().removeAll("ok", "warn");
            statusPill.getStyleClass().add(info.ok() ? "ok" : "warn");
            statusPill.setText(info.ok() ? "Pronto" : "Não encontrado");
            versionValue.setText(info.version() == null || info.version().isBlank() ? "—" : "v" + info.version());
            directoryValue.setText(info.directory() == null || info.directory().isBlank() ? "—" : info.directory());
            currentDirectory = info.directory() == null || "—".equals(info.directory()) ? "" : info.directory();
            Path dir = currentDirectory.isBlank() ? null : Path.of(currentDirectory);
            openFolder.setDisable(dir == null || !Files.isDirectory(dir));
            if (!busy) {
                update.setText(info.ok() ? "Atualizar" : "Instalar");
                if (lastMessage == null) {
                    setFeedback(info.ok() ? "ok" : "warn", info.ok() ? "Em uso pelo aplicativo." : info.note());
                } else {
                    setFeedback(lastStyle, lastMessage);
                }
            }
        }

        private void setFeedback(String style, String message) {
            feedback.getStyleClass().removeAll("ok", "warn", "error");
            feedback.getStyleClass().add(style == null ? "ok" : style);
            feedback.setText(message == null ? "" : message);
        }

        private void setBusy(boolean value) {
            busy = value;
            update.setDisable(value);
            versions.setDisable(value);
            openFolder.setDisable(value || currentDirectory.isBlank() || !Files.isDirectory(Path.of(currentDirectory)));
            versionBox.setDisable(value || versionBox.getItems().isEmpty());
            installVersion.setDisable(value || versionBox.getValue() == null);
        }

        /** Consulta a última versão, baixa (com novas tentativas) e instala. */
        private void runUpdate() {
            if (busy) {
                return;
            }
            setBusy(true);
            setFeedback("warn", "Consultando a última versão publicada...");
            Thread.ofVirtual().name("palco-bin-up-" + id).start(() -> {
                try {
                    BinaryManager.UpdateResult result = binaries.update(id, message ->
                            Platform.runLater(() -> {
                                lastMessage = message;
                                lastStyle = "warn";
                                setFeedback("warn", message);
                            }));
                    Platform.runLater(() -> {
                        setBusy(false);
                        lastMessage = result.message();
                        lastStyle = "ok";
                        if (result.changed()) {
                            host.toast(result.message(), ToastType.SUCCESS);
                            onChanged.run();
                        }
                        refresh();
                    });
                } catch (Exception e) {
                    if (e instanceof InterruptedException) {
                        Thread.currentThread().interrupt();
                    }
                    String reason = Net.reason(e);
                    Platform.runLater(() -> {
                        setBusy(false);
                        lastMessage = "Falha ao atualizar: " + reason;
                        lastStyle = "error";
                        setFeedback("error", lastMessage);
                        host.toast("Não foi possível atualizar " + displayName() + ".", ToastType.ERROR);
                    });
                }
            });
        }

        /** Lista as versões publicadas do binário (em segundo plano) e mostra a escolha. */
        private void loadVersions() {
            if (busy) {
                return;
            }
            setBusy(true);
            setFeedback("warn", "Consultando as versões disponíveis no GitHub...");
            Thread.ofVirtual().name("palco-bin-ver-" + id).start(() -> {
                try {
                    List<BinaryManager.VersionOption> list = binaries.availableVersions(id);
                    Platform.runLater(() -> showVersions(list));
                } catch (Exception e) {
                    if (e instanceof InterruptedException) {
                        Thread.currentThread().interrupt();
                    }
                    String reason = Net.reason(e);
                    Platform.runLater(() -> {
                        setBusy(false);
                        lastMessage = "Falha ao consultar as versões: " + reason;
                        lastStyle = "error";
                        setFeedback("error", lastMessage);
                        host.toast("Não foi possível listar as versões de " + displayName() + ".", ToastType.ERROR);
                    });
                }
            });
        }

        private void showVersions(List<BinaryManager.VersionOption> list) {
            if (list == null || list.isEmpty()) {
                setBusy(false);
                lastMessage = "Nenhuma versão publicada foi encontrada para " + displayName() + " neste sistema.";
                lastStyle = "warn";
                setFeedback("warn", lastMessage);
                return;
            }
            versionBox.getItems().setAll(list);
            versionBox.getSelectionModel().select(0);
            versionPicker.setVisible(true);
            versionPicker.setManaged(true);
            setBusy(false);
            lastMessage = list.size() + " versões disponíveis — a primeira é a última. Escolha uma e clique em “Instalar versão”.";
            lastStyle = "ok";
            setFeedback("ok", lastMessage);
        }

        /** Baixa e instala a versão escolhida na lista (mais nova ou não). */
        private void runInstallVersion() {
            BinaryManager.VersionOption option = versionBox.getValue();
            if (busy || option == null) {
                return;
            }
            setBusy(true);
            setFeedback("warn", "Baixando " + displayName() + " (" + option.label() + ")...");
            Thread.ofVirtual().name("palco-bin-inst-" + id).start(() -> {
                try {
                    BinaryManager.UpdateResult result = binaries.installVersion(id, option, message ->
                            Platform.runLater(() -> {
                                lastMessage = message;
                                lastStyle = "warn";
                                setFeedback("warn", message);
                            }));
                    Platform.runLater(() -> {
                        setBusy(false);
                        lastMessage = result.message();
                        lastStyle = "ok";
                        if (result.changed()) {
                            host.toast(result.message(), ToastType.SUCCESS);
                            onChanged.run();
                        }
                        refresh();
                    });
                } catch (Exception e) {
                    if (e instanceof InterruptedException) {
                        Thread.currentThread().interrupt();
                    }
                    String reason = Net.reason(e);
                    Platform.runLater(() -> {
                        setBusy(false);
                        lastMessage = "Falha ao instalar: " + reason;
                        lastStyle = "error";
                        setFeedback("error", lastMessage);
                        host.toast("Não foi possível instalar " + displayName() + ".", ToastType.ERROR);
                    });
                }
            });
        }
    }
}
