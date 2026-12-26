package br.com.palco.download;

import br.com.palco.domain.DownloadRecord;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Índice de vídeos baixados. É consultado pelo resolvedor de streams para que
 * um vídeo já baixado seja reproduzido automaticamente a partir do disco.
 */
public final class DownloadStore {
    private static final class DownloadIndex {
        public List<DownloadRecord> records = new ArrayList<>();
    }

    private final Path indexFile;
    private final ObjectMapper mapper;
    private final Map<String, DownloadRecord> records = new LinkedHashMap<>();
    private final CopyOnWriteArrayList<Runnable> listeners = new CopyOnWriteArrayList<>();

    public DownloadStore(Path indexFile, ObjectMapper mapper) {
        this.indexFile = indexFile;
        this.mapper = mapper.copy().enable(SerializationFeature.INDENT_OUTPUT);
        load();
    }

    private synchronized void load() {
        if (!Files.isRegularFile(indexFile)) {
            return;
        }
        try {
            DownloadIndex index = mapper.readValue(indexFile.toFile(), DownloadIndex.class);
            if (index != null && index.records != null) {
                for (DownloadRecord record : index.records) {
                    if (record != null && record.videoId != null && !record.videoId.isBlank()) {
                        records.put(record.videoId, record);
                    }
                }
            }
        } catch (IOException e) {
            System.err.println("[Palco] Índice de downloads inválido; iniciando vazio: " + e.getMessage());
        }
    }

    public synchronized Optional<DownloadRecord> find(String videoId) {
        if (videoId == null) {
            return Optional.empty();
        }
        DownloadRecord record = records.get(videoId);
        if (record == null || record.path == null || record.path.isBlank()) {
            return Optional.empty();
        }
        Path path = Path.of(record.path);
        if (!Files.isRegularFile(path) || fileSize(path) <= 0) {
            return Optional.empty();
        }
        return Optional.of(record);
    }

    public synchronized boolean isDownloaded(String videoId) {
        return find(videoId).isPresent();
    }

    public synchronized void put(DownloadRecord record) {
        if (record == null || record.videoId == null || record.videoId.isBlank()) {
            return;
        }
        records.put(record.videoId, record);
        save();
        notifyListeners();
    }

    public synchronized void remove(String videoId, boolean deleteFile) {
        DownloadRecord removed = records.remove(videoId);
        if (removed == null) {
            return;
        }
        if (deleteFile && removed.path != null && !removed.path.isBlank()) {
            Path file = Path.of(removed.path);
            try {
                Files.deleteIfExists(file);
            } catch (IOException ignored) {
            }
            // Apaga também as sobras do download (ex.: o áudio .m4a baixado em separado).
            DownloadFiles.deleteLeftovers(file, removed.videoId);
        }
        save();
        notifyListeners();
    }

    /**
     * Remove sobras de downloads antigos (áudio .m4a, partes .fNNN.*, .part) que
     * ficaram ao lado de vídeos já baixados. Roda em segundo plano ao iniciar.
     */
    public int cleanupLeftovers() {
        int removed = 0;
        for (DownloadRecord record : all()) {
            if (record.path != null && !record.path.isBlank()) {
                removed += DownloadFiles.deleteLeftovers(Path.of(record.path), record.videoId).size();
            }
        }
        return removed;
    }

    public synchronized Collection<DownloadRecord> all() {
        return new ArrayList<>(records.values());
    }

    public void addListener(Runnable listener) {
        if (listener != null) {
            listeners.add(listener);
        }
    }

    public void removeListener(Runnable listener) {
        listeners.remove(listener);
    }

    private void notifyListeners() {
        for (Runnable listener : listeners) {
            try {
                listener.run();
            } catch (RuntimeException ignored) {
            }
        }
    }

    private void save() {
        try {
            Files.createDirectories(indexFile.getParent());
            DownloadIndex index = new DownloadIndex();
            index.records = new ArrayList<>(records.values());
            Path tmp = indexFile.resolveSibling(indexFile.getFileName() + ".tmp");
            mapper.writeValue(tmp.toFile(), index);
            try {
                Files.move(tmp, indexFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicNotSupported) {
                Files.move(tmp, indexFile, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            System.err.println("[Palco] Falha ao salvar índice de downloads: " + e.getMessage());
        }
    }

    private static long fileSize(Path path) {
        try {
            return Files.size(path);
        } catch (IOException e) {
            return 0;
        }
    }
}
