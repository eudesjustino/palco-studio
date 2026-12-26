package br.com.palco.playlist;

import br.com.palco.domain.Video;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import javafx.collections.ListChangeListener;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Salva a fila do culto em {@code queue.json} (na pasta de dados) e a restaura
 * na próxima abertura do aplicativo, para que a sequência montada pelo operador
 * não se perca ao fechar o Palco Studio.
 *
 * <p>As gravações são agrupadas (debounce de 250 ms) e feitas em uma thread
 * própria, com escrita atômica (arquivo temporário + troca), para não travar a
 * interface. {@link #flush()} grava imediatamente e é chamado no encerramento.</p>
 */
public final class QueueStore implements AutoCloseable {
    private static final long DEBOUNCE_MS = 250;
    private static final int FORMAT_VERSION = 1;

    @JsonIgnoreProperties(ignoreUnknown = true)
    static final class QueueFile {
        public int version = FORMAT_VERSION;
        public List<Video> items = new ArrayList<>();
    }

    private final Path file;
    private final ObjectMapper mapper;
    private final ScheduledExecutorService scheduler;
    private final Object lock = new Object();
    private ScheduledFuture<?> pending;
    private volatile List<Video> snapshot = List.of();
    private PlaylistService playlist;
    private volatile boolean closed;

    public QueueStore(Path file, ObjectMapper mapper) {
        this.file = file;
        this.mapper = mapper;
        this.scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "palco-queue-save");
            thread.setDaemon(true);
            return thread;
        });
    }

    /**
     * Lê a fila salva e devolve os itens válidos, na ordem original. Itens que
     * são arquivos do computador e não existem mais são descartados (o arquivo
     * pode ter sido movido ou apagado); vídeos do YouTube ficam sempre, mesmo
     * que o download tenha sido apagado — nesse caso voltam a tocar online.
     */
    public List<Video> read() {
        if (!Files.isRegularFile(file)) {
            return List.of();
        }
        QueueFile data;
        try {
            data = mapper.readValue(file.toFile(), QueueFile.class);
        } catch (IOException | RuntimeException e) {
            System.err.println("[Palco] Fila salva inválida; iniciando com a fila vazia: " + e.getMessage());
            return List.of();
        }
        if (data == null || data.items == null) {
            return List.of();
        }
        List<Video> valid = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Video video : data.items) {
            if (video == null) {
                continue;
            }
            video.id = video.id == null ? "" : video.id.trim();
            if (video.id.isEmpty() || !seen.add(video.id)) {
                continue;
            }
            video.title = video.title == null ? "" : video.title;
            video.channel = video.channel == null ? "" : video.channel;
            video.label = video.label == null ? "" : video.label;
            video.url = video.url == null ? "" : video.url;
            video.thumbnailUrl = video.thumbnailUrl == null ? "" : video.thumbnailUrl;
            video.localPath = video.localPath == null ? "" : video.localPath;
            if (video.isLocalFile() && !Files.isRegularFile(Path.of(video.localPath))) {
                continue;
            }
            valid.add(video);
        }
        return valid;
    }

    /** Coloca a fila salva no {@link PlaylistService}; devolve quantos itens voltaram. */
    public int restore(PlaylistService target) {
        List<Video> items = read();
        target.restore(items);
        return items.size();
    }

    /** Passa a salvar a fila a cada mudança (inclusão, remoção, reordenação, título). */
    public void attach(PlaylistService service) {
        this.playlist = service;
        service.items().addListener((ListChangeListener<Video>) change -> schedule());
    }

    private void schedule() {
        if (closed || playlist == null) {
            return;
        }
        // A cópia é feita na thread que mudou a fila (a thread da interface):
        // a gravação em segundo plano usa só esta fotografia, sem tocar na lista observável.
        snapshot = List.copyOf(playlist.items());
        synchronized (lock) {
            if (pending != null) {
                pending.cancel(false);
            }
            pending = scheduler.schedule(this::saveQuietly, DEBOUNCE_MS, TimeUnit.MILLISECONDS);
        }
    }

    /** Grava a fila atual agora (usado ao encerrar o aplicativo). */
    public void flush() {
        if (playlist != null) {
            snapshot = List.copyOf(playlist.items());
        }
        synchronized (lock) {
            if (pending != null) {
                pending.cancel(false);
                pending = null;
            }
        }
        saveQuietly();
    }

    private void saveQuietly() {
        try {
            save(snapshot);
        } catch (IOException | RuntimeException e) {
            System.err.println("[Palco] Não foi possível salvar a fila em " + file + ": " + e.getMessage());
        }
    }

    /** Grava a lista informada em {@code queue.json} (escrita atômica). */
    public synchronized void save(List<Video> items) throws IOException {
        QueueFile data = new QueueFile();
        data.items = new ArrayList<>(items);
        // Mantém a fotografia atualizada: um flush posterior (ex.: encerramento)
        // grava exatamente esta lista em vez de uma fotografia antiga/vazia.
        snapshot = List.copyOf(items);
        if (file.getParent() != null) {
            Files.createDirectories(file.getParent());
        }
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        mapper.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), data);
        try {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    public Path file() {
        return file;
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        flush();
        closed = true;
        scheduler.shutdownNow();
    }
}
