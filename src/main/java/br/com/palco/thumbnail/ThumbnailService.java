package br.com.palco.thumbnail;

import br.com.palco.domain.Video;
import br.com.palco.core.Net;
import javafx.application.Platform;
import javafx.scene.image.Image;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Carrega miniaturas com cache em memória e em disco. O cache em disco evita
 * baixar a mesma imagem de novo e é limpo periodicamente: arquivos com mais de
 * {@value #MAX_AGE_DAYS} dias sem uso são apagados e o total fica limitado a
 * {@value #MAX_DISK_FILES} imagens / {@value #MAX_DISK_MB} MB (as mais antigas
 * saem primeiro).
 */
public final class ThumbnailService {
    /**
     * Máximo de miniaturas na memória. Cada miniatura é decodificada em 480x270
     * (~0,5 MB), então 160 imagens ficam em torno de 80 MB no pior caso — antes
     * eram 400 imagens em 640x360 (até ~370 MB).
     */
    private static final int MAX_MEMORY_IMAGES = 160;
    /** Idade máxima de uma miniatura guardada em disco (dias sem ser usada). */
    static final int MAX_AGE_DAYS = 14;
    static final int MAX_DISK_FILES = 800;
    static final int MAX_DISK_MB = 60;
    private static final long MAX_DISK_BYTES = MAX_DISK_MB * 1024L * 1024L;
    private static final long MAINTENANCE_HOURS = 6;

    private final Path cacheDir;
    private final HttpClient http;
    private final ExecutorService executor = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(r, "palco-thumbnail");
        t.setDaemon(true);
        return t;
    });
    private final Map<String, Image> memory = new ConcurrentHashMap<>();
    private final Map<String, List<Consumer<Image>>> waiters = new ConcurrentHashMap<>();
    private final Map<String, AtomicBoolean> loading = new ConcurrentHashMap<>();
    private final ScheduledExecutorService maintenance = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "palco-thumbnail-cleanup");
        t.setDaemon(true);
        return t;
    });

    public ThumbnailService(Path cacheDir) {
        this.cacheDir = cacheDir;
        this.http = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.ALWAYS)
                .connectTimeout(Duration.ofSeconds(8))
                .build();
        try {
            Files.createDirectories(cacheDir);
        } catch (IOException ignored) {
        }
    }

    public Path cachedFile(String videoId) {
        return cacheDir.resolve(videoId + ".jpg");
    }

    /** Agenda a limpeza do cache em disco: ao iniciar e depois a cada 6 horas. */
    public void startMaintenance() {
        maintenance.scheduleWithFixedDelay(() -> {
            try {
                cleanupCache();
            } catch (RuntimeException ignored) {
            }
        }, 2, MAINTENANCE_HOURS * 3600, TimeUnit.SECONDS);
    }

    /**
     * Limpa o cache em disco: apaga miniaturas sem uso há mais de {@value #MAX_AGE_DAYS} dias,
     * restos de download antigos e, se ainda ficar grande, as mais antigas até caber em
     * {@value #MAX_DISK_FILES} arquivos / {@value #MAX_DISK_MB} MB.
     *
     * @return quantidade de arquivos apagados
     */
    public int cleanupCache() {
        List<Path> files = new ArrayList<>();
        try (var stream = Files.list(cacheDir)) {
            stream.filter(Files::isRegularFile).forEach(files::add);
        } catch (IOException e) {
            return 0;
        }
        long now = System.currentTimeMillis();
        long maxAgeMs = MAX_AGE_DAYS * 24L * 3600L * 1000L;
        List<Path> candidates = new ArrayList<>();
        long totalBytes = 0;
        int removed = 0;
        for (Path file : files) {
            String name = file.getFileName().toString();
            long modified;
            long size;
            try {
                modified = Files.getLastModifiedTime(file).toMillis();
                size = Files.size(file);
            } catch (IOException e) {
                continue;
            }
            if (name.contains(".part-")) {
                // Restos de download interrompido: só apaga se forem antigos.
                if (now - modified > 3600_000L) {
                    if (delete(file)) {
                        removed++;
                    }
                } else {
                    totalBytes += size;
                }
                continue;
            }
            if (now - modified > maxAgeMs) {
                if (delete(file)) {
                    removed++;
                    continue;
                }
            }
            candidates.add(file);
            totalBytes += size;
        }
        if (candidates.size() > MAX_DISK_FILES || totalBytes > MAX_DISK_BYTES) {
            candidates.sort(Comparator.comparingLong(ThumbnailService::lastModified));
            int count = candidates.size();
            for (Path file : candidates) {
                if (count <= MAX_DISK_FILES && totalBytes <= MAX_DISK_BYTES) {
                    break;
                }
                long size = 0;
                try {
                    size = Files.size(file);
                } catch (IOException ignored) {
                }
                if (delete(file)) {
                    removed++;
                    count--;
                    totalBytes -= size;
                }
            }
        }
        return removed;
    }

    private static long lastModified(Path file) {
        try {
            return Files.getLastModifiedTime(file).toMillis();
        } catch (IOException e) {
            return 0;
        }
    }

    private static boolean delete(Path file) {
        try {
            return Files.deleteIfExists(file);
        } catch (IOException e) {
            return false;
        }
    }

    /** Marca a miniatura como usada agora (para a limpeza respeitar o uso recente). */
    private void touch(Path file) {
        try {
            Files.setLastModifiedTime(file, FileTime.fromMillis(System.currentTimeMillis()));
        } catch (IOException ignored) {
        }
    }

    public Image memoryImage(String videoId) {
        return memory.get(videoId);
    }

    /**
     * Entrega a miniatura via callback na thread JavaFX. Se ainda não existir,
     * baixa em segundo plano e entrega quando terminar.
     */
    public void load(Video video, Consumer<Image> callback) {
        if (video == null || callback == null || video.isLocalFile()) {
            return;
        }
        String id = video.id;
        Image cached = memory.get(id);
        if (cached != null) {
            callback.accept(cached);
            return;
        }
        List<Consumer<Image>> list = waiters.computeIfAbsent(id, k -> new CopyOnWriteArrayList<>());
        list.add(callback);

        Path file = cachedFile(id);
        if (Files.isRegularFile(file)) {
            startLoad(id, file, null);
            return;
        }
        AtomicBoolean flag = loading.computeIfAbsent(id, k -> new AtomicBoolean(false));
        if (!flag.compareAndSet(false, true)) {
            return;
        }
        String primary = video.thumbnailUrl == null || video.thumbnailUrl.isBlank()
                ? "https://i.ytimg.com/vi/" + id + "/hq720.jpg"
                : video.thumbnailUrl;
        executor.submit(() -> {
            try {
                boolean ok = download(primary, file);
                if (!ok) {
                    ok = download("https://i.ytimg.com/vi/" + id + "/mqdefault.jpg", file);
                }
                if (ok) {
                    Image image = createImage(file);
                    Platform.runLater(() -> publish(id, image));
                } else {
                    waiters.remove(id);
                }
            } finally {
                flag.set(false);
            }
        });
    }

    /** Pré-carrega miniaturas em segundo plano (usado após uma busca). */
    public void prefetch(List<Video> videos) {
        if (videos == null) {
            return;
        }
        for (Video video : videos) {
            load(video, image -> { });
        }
    }

    private void startLoad(String id, Path file, Path ignored) {
        AtomicBoolean flag = loading.computeIfAbsent(id, k -> new AtomicBoolean(false));
        if (!flag.compareAndSet(false, true)) {
            return;
        }
        executor.submit(() -> {
            try {
                // Usada agora: renova a data para a limpeza do cache respeitar o uso recente.
                touch(file);
                Image image = createImage(file);
                if (image != null && !image.isError()) {
                    Platform.runLater(() -> publish(id, image));
                } else {
                    waiters.remove(id);
                }
            } finally {
                flag.set(false);
            }
        });
    }

    private Image createImage(Path file) {
        try {
            return new Image(file.toUri().toString(), 480, 270, true, true, true);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private void publish(String id, Image image) {
        if (image == null || image.isError()) {
            waiters.remove(id);
            return;
        }
        if (memory.size() >= MAX_MEMORY_IMAGES) {
            memory.clear();
        }
        memory.put(id, image);
        List<Consumer<Image>> callbacks = waiters.remove(id);
        if (callbacks != null) {
            for (Consumer<Image> callback : callbacks) {
                try {
                    callback.accept(image);
                } catch (RuntimeException ignored) {
                }
            }
        }
    }

    private boolean download(String url, Path destination) {
        Path part = destination.resolveSibling(destination.getFileName() + ".part-" + Thread.currentThread().getId());
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(20))
                    .header("User-Agent", "PalcoStudio/1.0")
                    .GET()
                    .build();
            // Duas tentativas: se o servidor falhar (429/5xx), tenta de novo antes de desistir.
            HttpResponse<InputStream> response = Net.send(http, request, HttpResponse.BodyHandlers.ofInputStream(), 2, null);
            if (response.statusCode() / 100 != 2) {
                return false;
            }
            try (InputStream in = response.body()) {
                Files.copy(in, part, StandardCopyOption.REPLACE_EXISTING);
            }
            if (Files.size(part) < 500) {
                Files.deleteIfExists(part);
                return false;
            }
            try {
                Files.move(part, destination, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicNotSupported) {
                Files.move(part, destination, StandardCopyOption.REPLACE_EXISTING);
            }
            return true;
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            try {
                Files.deleteIfExists(part);
            } catch (IOException ignored) {
            }
            return false;
        }
    }

    public void shutdown() {
        executor.shutdownNow();
    }
}
