package br.com.palco.ui;

import br.com.palco.media.PlaybackService.PrepState;
import javafx.beans.value.ObservableValue;
import javafx.scene.control.Label;

/**
 * Selo do preparo preditivo no cartão da busca e na linha da Fila: mostra
 * "Pronto" (link resolvido e janela de partida no cache local — abre em menos
 * de 1 s) ou "Preparando". Fica oculto quando o vídeo ainda não entrou no
 * preparo (ou é arquivo local / já baixado, que abrem direto do disco).
 */
final class PrepBadge extends Label {

    PrepBadge(ObservableValue<PrepState> state) {
        getStyleClass().add("prep-badge");
        setMouseTransparent(true);
        state.addListener((obs, old, value) -> apply(value));
        apply(state.getValue());
    }

    private void apply(PrepState state) {
        PrepState s = state == null ? PrepState.NONE : state;
        getStyleClass().removeAll("prep-ready", "prep-preparing");
        switch (s) {
            case READY -> {
                setText("● Pronto");
                getStyleClass().add("prep-ready");
                setVisible(true);
                setManaged(true);
                Ui.tooltip(this, "Pronto para tocar: o link e os primeiros segundos já estão no computador — "
                        + "o vídeo abre em menos de 1 s.");
            }
            case PREPARING -> {
                setText("◌ Preparando");
                getStyleClass().add("prep-preparing");
                setVisible(true);
                setManaged(true);
                Ui.tooltip(this, "Preparando: buscando o link e os primeiros segundos para o vídeo abrir rápido.");
            }
            default -> {
                setText("");
                setVisible(false);
                setManaged(false);
            }
        }
    }
}
