package br.com.palco.ui;

import javafx.beans.property.LongProperty;
import javafx.beans.property.ReadOnlyLongProperty;
import javafx.beans.property.ReadOnlyLongWrapper;
import javafx.beans.property.SimpleLongProperty;
import javafx.scene.Cursor;
import javafx.scene.input.MouseEvent;
import javafx.scene.layout.Region;

import java.util.function.Consumer;

/**
 * Barra de progresso arrastável (estilo player de vídeo):
 * <ul>
 *   <li>o trilho claro mostra o trecho do vídeo que já foi carregado (buffer);</li>
 *   <li>o trilho colorido mostra a posição atual da reprodução;</li>
 *   <li>clicar em qualquer ponto leva a reprodução para lá e arrastar acompanha
 *       o ponteiro continuamente, mostrando o tempo do ponto escolhido até
 *       soltar o botão;</li>
 *   <li>o arrasto é limitado ao trecho já carregado.</li>
 * </ul>
 */
public final class SeekBar extends Region {
    private static final double THUMB = 14;
    private static final double TRACK_H = 5;

    private final Region track = new Region();
    private final Region buffer = new Region();
    private final Region fill = new Region();
    private final Region thumb = new Region();
    private final LongProperty time = new SimpleLongProperty(0);
    private final LongProperty length = new SimpleLongProperty(0);
    private final LongProperty buffered = new SimpleLongProperty(0);
    private final ReadOnlyLongWrapper displayedTime = new ReadOnlyLongWrapper(0);

    private Consumer<Long> onSeek = ms -> {
    };
    private boolean dragging;
    private long dragMillis;

    public SeekBar() {
        getStyleClass().add("seek-bar");
        track.getStyleClass().add("seek-bar-track");
        buffer.getStyleClass().add("seek-bar-buffer");
        fill.getStyleClass().add("seek-bar-fill");
        thumb.getStyleClass().add("seek-bar-thumb");
        track.setMouseTransparent(true);
        buffer.setMouseTransparent(true);
        fill.setMouseTransparent(true);
        thumb.setMouseTransparent(true);
        getChildren().addAll(track, buffer, fill, thumb);
        setMinHeight(24);
        setPrefHeight(24);
        setMaxHeight(24);
        setMinWidth(120);
        setCursor(Cursor.HAND);
        setFocusTraversable(false);

        time.addListener((obs, old, value) -> {
            if (!dragging) {
                refresh();
            }
        });
        length.addListener((obs, old, value) -> refresh());
        buffered.addListener((obs, old, value) -> refresh());

        addEventHandler(MouseEvent.MOUSE_PRESSED, event -> {
            if (length.get() <= 0) {
                return;
            }
            dragging = true;
            dragMillis = millisAt(event.getX());
            refresh();
            event.consume();
        });
        addEventHandler(MouseEvent.MOUSE_DRAGGED, event -> {
            if (!dragging) {
                return;
            }
            dragMillis = millisAt(event.getX());
            refresh();
            event.consume();
        });
        addEventHandler(MouseEvent.MOUSE_RELEASED, event -> {
            if (!dragging) {
                return;
            }
            dragging = false;
            dragMillis = millisAt(event.getX());
            refresh();
            onSeek.accept(dragMillis);
            event.consume();
        });
    }

    /** Duração total do vídeo em milissegundos. */
    public LongProperty lengthProperty() {
        return length;
    }

    /** Posição atual da reprodução em milissegundos. */
    public LongProperty timeProperty() {
        return time;
    }

    /** Trecho já carregado (buffer) em milissegundos. */
    public LongProperty bufferedProperty() {
        return buffered;
    }

    /** Tempo exibido: o da reprodução ou, durante o arrasto, o ponto escolhido. */
    public ReadOnlyLongProperty displayedTimeProperty() {
        return displayedTime.getReadOnlyProperty();
    }

    public void setOnSeek(Consumer<Long> listener) {
        onSeek = listener == null ? ms -> {
        } : listener;
    }

    public boolean isDragging() {
        return dragging;
    }

    /** Maior ponto (ms) permitido para arrastar: o fim do trecho já carregado. */
    private long maxSeekMillis() {
        long total = length.get();
        long loaded = buffered.get();
        if (total <= 0 || loaded <= 0) {
            return 0;
        }
        return Math.min(total, loaded);
    }

    private long millisAt(double x) {
        long total = length.get();
        if (total <= 0) {
            return 0;
        }
        double usable = Math.max(1, getWidth() - THUMB);
        double fraction = Math.max(0, Math.min(1, (x - THUMB / 2) / usable));
        long ms = Math.round(fraction * total);
        return Math.max(0, Math.min(ms, maxSeekMillis()));
    }

    private double fractionOf(long millis) {
        long total = length.get();
        if (total <= 0) {
            return 0;
        }
        return Math.max(0, Math.min(1, (double) millis / total));
    }

    private void refresh() {
        long total = length.get();
        long shown = dragging ? dragMillis : Math.max(0, Math.min(time.get(), Math.max(0, total)));
        displayedTime.set(shown);
        requestLayout();
    }

    @Override
    protected void layoutChildren() {
        double width = getWidth();
        double height = getHeight();
        double usable = Math.max(1, width - THUMB);
        double centerY = height / 2;
        double playFraction = fractionOf(displayedTime.get());
        double bufferFraction = Math.max(playFraction, fractionOf(Math.min(buffered.get(), length.get())));

        track.resizeRelocate(THUMB / 2, centerY - TRACK_H / 2, usable, TRACK_H);
        buffer.resizeRelocate(THUMB / 2, centerY - TRACK_H / 2, Math.max(0, usable * bufferFraction), TRACK_H);
        fill.resizeRelocate(THUMB / 2, centerY - TRACK_H / 2, Math.max(0, usable * playFraction), TRACK_H);
        thumb.resizeRelocate(THUMB / 2 + usable * playFraction - THUMB / 2, centerY - THUMB / 2, THUMB, THUMB);
    }
}
