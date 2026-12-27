package br.com.palco.playlist;

import br.com.palco.domain.Video;
import javafx.beans.property.IntegerProperty;
import javafx.beans.property.SimpleIntegerProperty;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;

import java.util.List;

/**
 * Fila/sequência de reprodução. A interface observa estas propriedades.
 */
public final class PlaylistService {
    private final ObservableList<Video> items = FXCollections.observableArrayList();
    private final IntegerProperty currentIndex = new SimpleIntegerProperty(-1);

    public ObservableList<Video> items() {
        return items;
    }

    public IntegerProperty currentIndexProperty() {
        return currentIndex;
    }

    public int currentIndex() {
        return currentIndex.get();
    }

    public void setCurrentIndex(int index) {
        if (index < -1 || index >= items.size()) {
            currentIndex.set(-1);
        } else {
            currentIndex.set(index);
        }
    }

    public Video current() {
        int i = currentIndex.get();
        return i >= 0 && i < items.size() ? items.get(i) : null;
    }

    public int indexOf(String videoId) {
        for (int i = 0; i < items.size(); i++) {
            if (items.get(i).id.equals(videoId)) {
                return i;
            }
        }
        return -1;
    }

    public boolean contains(String videoId) {
        return indexOf(videoId) >= 0;
    }

    /** Adiciona ao final; retorna false se já estiver na fila. */
    public boolean add(Video video) {
        if (video == null || contains(video.id)) {
            return false;
        }
        items.add(video);
        return true;
    }

    /**
     * Coloca o vídeo como atual: se já existir na fila, apenas seleciona;
     * caso contrário, insere logo após o item atual (ou ao final).
     */
    public int playNow(Video video) {
        int existing = indexOf(video.id);
        if (existing >= 0) {
            currentIndex.set(existing);
            return existing;
        }
        int current = currentIndex.get();
        int insertAt = (current >= 0 && current < items.size()) ? current + 1 : items.size();
        items.add(insertAt, video);
        currentIndex.set(insertAt);
        return insertAt;
    }

    /**
     * Define (ou limpa) o título personalizado do item da fila, mantendo o
     * nome original do vídeo. Dispara a atualização das telas que observam a fila.
     */
    public boolean setLabel(int index, String label) {
        if (index < 0 || index >= items.size()) {
            return false;
        }
        Video video = items.get(index);
        video.label = label == null ? "" : label.trim();
        items.set(index, video);
        return true;
    }

    /**
     * Fixa (ou solta) um item da Fila no cache local. Dispara a atualização das
     * telas e a gravação da Fila (o pino vive no próprio item).
     */
    public boolean setPinned(int index, boolean pinned) {
        if (index < 0 || index >= items.size()) {
            return false;
        }
        Video video = items.get(index);
        if (video == null || video.pinned == pinned) {
            return false;
        }
        video.pinned = pinned;
        items.set(index, video);
        return true;
    }

    public boolean remove(int index) {
        if (index < 0 || index >= items.size()) {
            return false;
        }
        int current = currentIndex.get();
        items.remove(index);
        if (items.isEmpty()) {
            currentIndex.set(-1);
        } else if (index < current) {
            currentIndex.set(current - 1);
        } else if (index == current) {
            currentIndex.set(-1);
        }
        return true;
    }

    /** Remove pelo id do vídeo; devolve o item removido (ou null se não estava na fila). */
    public Video removeById(String videoId) {
        int index = indexOf(videoId);
        if (index < 0) {
            return null;
        }
        Video removed = items.get(index);
        remove(index);
        return removed;
    }

    /**
     * Repõe uma fila salva (abertura do aplicativo ou troca de dados): os itens
     * entram na mesma ordem, sem duplicar ids, e nenhum fica selecionado.
     */
    public int restore(List<Video> saved) {
        clear();
        if (saved == null) {
            return 0;
        }
        int added = 0;
        for (Video video : saved) {
            if (video != null && video.id != null && !video.id.isBlank() && add(video)) {
                added++;
            }
        }
        return added;
    }

    public boolean move(int from, int to) {
        if (from < 0 || from >= items.size() || to < 0 || to >= items.size() || from == to) {
            return false;
        }
        Video moved = items.remove(from);
        items.add(to, moved);
        int current = currentIndex.get();
        if (current == from) {
            currentIndex.set(to);
        } else if (from < current && to >= current) {
            currentIndex.set(current - 1);
        } else if (from > current && to <= current) {
            currentIndex.set(current + 1);
        }
        return true;
    }

    public void clear() {
        items.clear();
        currentIndex.set(-1);
    }
}
