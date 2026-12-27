package br.com.palco.domain;

import com.fasterxml.jackson.annotation.JsonIgnore;

import java.util.Locale;
import java.util.Objects;

/**
 * Vídeo do YouTube exibido na busca, na fila e nos players.
 */
public class Video {
    public String id = "";
    public String title = "";
    public String channel = "";
    public long durationSeconds = -1;
    public Long viewCount;
    public String thumbnailUrl = "";
    public String url = "";
    public boolean live;
    /**
     * Título personalizado definido pelo operador para a fila do culto
     * (ex.: "Louvor especial: Adriana, Provia e Verde"). Quando vazio, o
     * título original do YouTube é usado.
     */
    public String label = "";
    /**
     * Caminho de um arquivo de vídeo do próprio computador (mp4, mkv, mov...).
     * Quando preenchido, o item da fila toca direto do disco, sem internet.
     */
    public String localPath = "";
    /**
     * Item fixado no cache local (Fase C): não sai do cache por falta de
     * espaço e é pré-carregado por inteiro. Persistido com a Fila.
     */
    public boolean pinned;

    public Video() {
    }

    public Video(String id, String title, String channel, long durationSeconds, Long viewCount,
                 String thumbnailUrl, String url, boolean live) {
        this.id = id;
        this.title = title;
        this.channel = channel;
        this.durationSeconds = durationSeconds;
        this.viewCount = viewCount;
        this.thumbnailUrl = thumbnailUrl;
        this.url = url;
        this.live = live;
    }

    /** Título exibido ao operador: o personalizado, se houver; senão o original. */
    @JsonIgnore
    public String displayTitle() {
        return label == null || label.isBlank() ? title : label;
    }

    /** Verdadeiro quando o item é um arquivo de vídeo do computador. */
    @JsonIgnore
    public boolean isLocalFile() {
        return localPath != null && !localPath.isBlank();
    }

    /** Verdadeiro quando o operador deu um nome próprio ao item da fila. */
    @JsonIgnore
    public boolean hasCustomLabel() {
        return label != null && !label.isBlank();
    }

    @JsonIgnore
    public String watchUrl() {
        if (url != null && !url.isBlank()) {
            return url;
        }
        return "https://www.youtube.com/watch?v=" + id;
    }

    @JsonIgnore
    public String durationLabel() {
        if (live) {
            return "AO VIVO";
        }
        if (durationSeconds <= 0) {
            return "";
        }
        long total = durationSeconds;
        long hours = total / 3600;
        long minutes = (total % 3600) / 60;
        long seconds = total % 60;
        if (hours > 0) {
            return String.format(Locale.ROOT, "%d:%02d:%02d", hours, minutes, seconds);
        }
        return String.format(Locale.ROOT, "%d:%02d", minutes, seconds);
    }

    @JsonIgnore
    public String viewsLabel() {
        if (viewCount == null || viewCount <= 0) {
            return "";
        }
        long v = viewCount;
        if (v >= 1_000_000_000L) {
            return String.format(Locale.forLanguageTag("pt-BR"), "%.1f bi de visualizações", v / 1_000_000_000.0);
        }
        if (v >= 1_000_000L) {
            return String.format(Locale.forLanguageTag("pt-BR"), "%.1f mi de visualizações", v / 1_000_000.0);
        }
        if (v >= 1_000L) {
            return String.format(Locale.forLanguageTag("pt-BR"), "%.1f mil visualizações", v / 1_000.0);
        }
        return v + " visualizações";
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof Video other)) {
            return false;
        }
        return Objects.equals(id, other.id);
    }

    @Override
    public int hashCode() {
        return Objects.hashCode(id);
    }

    @Override
    public String toString() {
        return title;
    }
}
