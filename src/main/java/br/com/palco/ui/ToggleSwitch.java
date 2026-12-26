package br.com.palco.ui;

import javafx.animation.TranslateTransition;
import javafx.beans.property.BooleanProperty;
import javafx.beans.property.SimpleBooleanProperty;
import javafx.css.PseudoClass;
import javafx.geometry.Pos;
import javafx.scene.Cursor;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.util.Duration;

/**
 * Switch liga/desliga estilizado via CSS (.toggle-switch e :on).
 */
public final class ToggleSwitch extends StackPane {
    private static final PseudoClass ON = PseudoClass.getPseudoClass("on");
    private static final double TRACK_W = 46;
    private static final double TRACK_H = 26;
    private static final double THUMB = 20;
    private static final double TRAVEL = TRACK_W - THUMB - 6;

    private final BooleanProperty selected = new SimpleBooleanProperty(false);
    private final Region thumb = new Region();

    public ToggleSwitch() {
        getStyleClass().add("toggle-switch");
        setMinSize(TRACK_W, TRACK_H);
        setPrefSize(TRACK_W, TRACK_H);
        setMaxSize(TRACK_W, TRACK_H);
        setAlignment(Pos.CENTER_LEFT);
        setPadding(new javafx.geometry.Insets(3));
        setCursor(Cursor.HAND);
        setFocusTraversable(false);

        thumb.getStyleClass().add("toggle-thumb");
        thumb.setMinSize(THUMB, THUMB);
        thumb.setPrefSize(THUMB, THUMB);
        thumb.setMaxSize(THUMB, THUMB);
        getChildren().add(thumb);

        selected.addListener((obs, old, value) -> {
            pseudoClassStateChanged(ON, value);
            TranslateTransition transition = new TranslateTransition(Duration.millis(120), thumb);
            transition.setToX(value ? TRAVEL : 0);
            transition.play();
        });
        setOnMouseClicked(event -> selected.set(!selected.get()));
    }

    public BooleanProperty selectedProperty() {
        return selected;
    }

    public boolean isSelected() {
        return selected.get();
    }

    public void setSelected(boolean value) {
        selected.set(value);
        pseudoClassStateChanged(ON, value);
        thumb.setTranslateX(value ? TRAVEL : 0);
    }
}
