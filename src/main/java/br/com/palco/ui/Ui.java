package br.com.palco.ui;

import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.Tooltip;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.util.Duration;

public final class Ui {
    public static final String TEXT = "#F4F6FB";
    public static final String MUTED = "#98A1B7";
    public static final String SOFT = "#C9CFDE";
    public static final String ACCENT = "#FF5A4F";

    private Ui() {
    }

    public static Label label(String text, String... styleClasses) {
        Label label = new Label(text == null ? "" : text);
        label.getStyleClass().addAll(styleClasses);
        return label;
    }

    public static Button button(String text, String iconName, String... styleClasses) {
        Button button = new Button(text);
        button.getStyleClass().addAll(styleClasses);
        if (iconName != null) {
            String color = "btn-primary".equals(last(styleClasses)) || has(styleClasses, "btn-primary")
                    ? "#FFFFFF" : SOFT;
            button.setGraphic(Icons.icon(iconName, 16, color));
            button.setGraphicTextGap(8);
        }
        button.setFocusTraversable(false);
        return button;
    }

    public static Button iconButton(String iconName, String tooltip, String... styleClasses) {
        Button button = new Button();
        button.getStyleClass().addAll(styleClasses);
        if (!has(styleClasses, "btn-icon")) {
            button.getStyleClass().add("btn-icon");
        }
        String color = has(styleClasses, "btn-primary") ? "#FFFFFF" : SOFT;
        button.setGraphic(Icons.icon(iconName, 17, color));
        button.setFocusTraversable(false);
        if (tooltip != null && !tooltip.isBlank()) {
            tooltip(button, tooltip);
        }
        return button;
    }

    public static void tooltip(Node node, String text) {
        if (node == null || text == null || text.isBlank()) {
            return;
        }
        Tooltip tip = new Tooltip(text);
        tip.setShowDelay(Duration.millis(350));
        tip.setHideDelay(Duration.millis(80));
        tip.setWrapText(true);
        tip.setMaxWidth(320);
        tip.setStyle("-fx-background-color: #1C2233; -fx-text-fill: #F4F6FB; -fx-font-size: 12px; "
                + "-fx-background-radius: 10; -fx-padding: 8 11 8 11; "
                + "-fx-effect: dropshadow(gaussian, rgba(0,0,0,0.45), 14, 0, 0, 6);");
        Tooltip.install(node, tip);
    }

    public static Region hspacer() {
        Region region = new Region();
        HBox.setHgrow(region, Priority.ALWAYS);
        return region;
    }

    public static Region vspacer() {
        Region region = new Region();
        VBox.setVgrow(region, Priority.ALWAYS);
        return region;
    }

    public static void grow(Node node) {
        HBox.setHgrow(node, Priority.ALWAYS);
    }

    public static void vgrow(Node node) {
        VBox.setVgrow(node, Priority.ALWAYS);
    }

    public static HBox pill(String text, String iconName, String... styleClasses) {
        HBox box = new HBox(6);
        box.setAlignment(Pos.CENTER);
        box.getStyleClass().addAll(styleClasses);
        if (iconName != null) {
            box.getChildren().add(Icons.icon(iconName, 13, SOFT));
        }
        Label label = new Label(text);
        label.getStyleClass().add("pill-text");
        box.getChildren().add(label);
        return box;
    }

    /** Copia um texto para a área de transferência do sistema. */
    public static void copyToClipboard(String text) {
        if (text == null || text.isBlank()) {
            return;
        }
        javafx.scene.input.ClipboardContent content = new javafx.scene.input.ClipboardContent();
        content.putString(text);
        javafx.scene.input.Clipboard.getSystemClipboard().setContent(content);
    }

    public static boolean has(String[] classes, String value) {
        if (classes == null) {
            return false;
        }
        for (String c : classes) {
            if (value.equals(c)) {
                return true;
            }
        }
        return false;
    }

    private static String last(String[] classes) {
        return classes == null || classes.length == 0 ? "" : classes[classes.length - 1];
    }
}
