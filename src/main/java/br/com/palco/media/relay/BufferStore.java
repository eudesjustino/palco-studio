package br.com.palco.media.relay;

import br.com.palco.core.Diag;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
import java.util.stream.Stream;

/**
 * Buffer persistente dos vídeos da Fila.
 *
 * <p>Quando um vídeo termina de tocar (ou é interrompido) e continua na Fila,
 * os bytes já baixados pelo relay não são jogados fora: ficam guardados em
 * {@code <tmp>/buffer}, por vídeo e qualidade ({@code <id>@<altura>-v.bin} e
 * {@code -a.bin} para o áudio DASH). Ao tocar o mesmo vídeo de novo, o relay
 * adota esse arquivo como começo do buffer e continua do ponto onde parou — e,
 * se o vídeo inteiro já estava guardado, nem precisa falar com a internet.</p>
 *
 * <p>O que sai da Fila é apagado ({@link #removeVideo(String)}). Há também um
 * teto de disco ({@link #DEFAULT_MAX_BYTES}): passando dele, os buffers usados
 * há mais tempo saem primeiro. Arquivos {@code .part} (em uso pelo relay)
 * nunca são tocados pela limpeza.</p>
 */
public final class BufferStore implements AutoCloseable {
    /** Teto padrão de disco para os buffers guardados (4 GB); pode ser trocado por -Dpalco.buffer.maxBytes. */
    public static final long DEFAULT_MAX_BYTES = Long.getLong("palco.buffer.maxBytes", 4L * 1024 * 1024 * 1024);

    /** Buffer guardado de uma faixa: arquivo e tamanho total conhecido (0 = desconhecido). */
    public record Saved(Path file, long total) {
    }

    private final Path dir;
    private final long maxBytes;
    private final Predicate<String> keep;
    private final AtomicLong partSeq = new AtomicLong();
    private final Map<String, Long> savedAt = new ConcurrentHashMap<>();

    public BufferStore(Path tmpDir) throws IOException {
        this(tmpDir, DEFAULT_MAX_BYTES, id -> true);
    }

    /**
     * @param keep diz se o vídeo ainda deve ter o buffer guardado (ex.: ainda está na Fila)
     */
    public BufferStore(Path tmpDir, long maxBytes, Predicate<String> keep) throws IOException {
        this.dir = tmpDir.resolve("buffer");
        this.maxBytes = Math.max(0, maxBytes);
        this.keep = keep == null ? id -> true : keep;
        Files.createDirectories(dir);
        cleanOrphans();
    }

    public Path dir() {
        return dir;
    }

    /** Nome seguro do arquivo de uma faixa ({@code chave|v} → {@code <chave>-v.bin}). */
    static String baseName(String cacheKey, String track) {
        String safe = cacheKey.replaceAll("[^A-Za-z0-9._@-]", "_");
        if (safe.length() > 90) {
            safe = safe.substring(0, 90);
        }
        return safe + "-" + track;
    }

    /**
     * Retira o buffer guardado de uma faixa para o relay usar. Devolve o
     * arquivo (já movido para um nome temporário) e o total conhecido, ou
     * {@code null} se não houver nada aproveitável.
     *
     * @param expectedTotal tamanho total informado pela URL (0 = desconhecido)
     */
    public synchronized Saved take(String cacheKey, String track, long expectedTotal) {
        if (cacheKey == null || cacheKey.isBlank()) {
            return null;
        }
        String name = baseName(cacheKey, track);
        Path file = dir.resolve(name + ".bin");
        if (!Files.isRegularFile(file)) {
            return null;
        }
        try {
            long size = Files.size(file);
            long total = readTotal(name);
            boolean totalChanged = total > 0 && expectedTotal > 0 && total != expectedTotal;
            if (size <= 0 || totalChanged || (expectedTotal > 0 && size > expectedTotal)
                    || (total > 0 && size > total)) {
                Diag.log("relay", "buffer guardado de " + cacheKey + " descartado (tamanho mudou)");
                deleteQuietly(file);
                deleteQuietly(dir.resolve(name + ".total"));
                return null;
            }
            Path out = dir.resolve(name + "." + partSeq.incrementAndGet() + ".part");
            Files.move(file, out, StandardCopyOption.REPLACE_EXISTING);
            deleteQuietly(dir.resolve(name + ".total"));
            return new Saved(out, total);
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * Guarda o arquivo de uma faixa (movido de onde estava). Só guarda se o
     * vídeo ainda for desejado ({@code keep}) e se o arquivo tiver dados.
     */
    public synchronized boolean put(String cacheKey, String track, Path file, long total) {
        if (cacheKey == null || cacheKey.isBlank() || file == null) {
            return false;
        }
        String videoId = videoIdOf(cacheKey);
        if (!keep.test(videoId)) {
            return false;
        }
        try {
            if (!Files.isRegularFile(file)) {
                return false;
            }
            long size = Files.size(file);
            if (size <= 0 || (total > 0 && size > total)) {
                return false;
            }
            String name = baseName(cacheKey, track);
            Path target = dir.resolve(name + ".bin");
            Files.move(file, target, StandardCopyOption.REPLACE_EXISTING);
            if (total > 0) {
                Files.writeString(dir.resolve(name + ".total"), Long.toString(total), StandardCharsets.UTF_8);
            }
            savedAt.put(name, System.currentTimeMillis());
            try {
                Files.setLastModifiedTime(target, FileTime.fromMillis(System.currentTimeMillis()));
            } catch (IOException ignored) {
            }
            enforceLimit(target);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /** Apaga os buffers de um vídeo que saiu da Fila. */
    public synchronized void removeVideo(String videoId) {
        if (videoId == null || videoId.isBlank()) {
            return;
        }
        String prefix = videoId.replaceAll("[^A-Za-z0-9._@-]", "_") + "@";
        try (Stream<Path> list = Files.list(dir)) {
            list.forEach(p -> {
                String n = p.getFileName().toString();
                if (n.startsWith(prefix) && (n.endsWith(".bin") || n.endsWith(".total"))) {
                    deleteQuietly(p);
                    savedAt.remove(n.replace(".bin", "").replace(".total", ""));
                }
            });
        } catch (IOException ignored) {
        }
    }

    /** Apaga os buffers de todos os vídeos que não estão na lista (Fila limpa/trocada). */
    public synchronized void keepOnly(java.util.Set<String> videoIds) {
        try (Stream<Path> list = Files.list(dir)) {
            list.forEach(p -> {
                String n = p.getFileName().toString();
                if (!(n.endsWith(".bin") || n.endsWith(".total")) || n.contains(".part")) {
                    return;
                }
                String id = videoIdOfFileName(n);
                if (id != null && (videoIds == null || !videoIds.contains(id))) {
                    deleteQuietly(p);
                }
            });
        } catch (IOException ignored) {
        }
    }

    /** Soma dos buffers guardados (bytes). */
    public synchronized long sizeBytes() {
        long sum = 0;
        try (Stream<Path> list = Files.list(dir)) {
            for (Path p : list.toList()) {
                String n = p.getFileName().toString();
                if (n.endsWith(".bin")) {
                    try {
                        sum += Files.size(p);
                    } catch (IOException ignored) {
                    }
                }
            }
        } catch (IOException ignored) {
        }
        return sum;
    }

    /** Quantos vídeos têm buffer guardado (só faixas de vídeo). */
    public synchronized int count() {
        try (Stream<Path> list = Files.list(dir)) {
            return (int) list.filter(p -> p.getFileName().toString().endsWith("-v.bin")).count();
        } catch (IOException e) {
            return 0;
        }
    }

    /** Vídeos com buffer guardado: id → bytes (faixa de vídeo). */
    public synchronized Map<String, Long> saved() {
        Map<String, Long> out = new java.util.LinkedHashMap<>();
        try (Stream<Path> list = Files.list(dir)) {
            for (Path p : list.toList()) {
                String n = p.getFileName().toString();
                if (!n.endsWith("-v.bin")) {
                    continue;
                }
                String id = videoIdOfFileName(n);
                if (id != null) {
                    try {
                        out.put(id, Files.size(p));
                    } catch (IOException ignored) {
                    }
                }
            }
        } catch (IOException ignored) {
        }
        return out;
    }

    /** Passando do teto, apaga os buffers usados há mais tempo (menos o recém-guardado). */
    private void enforceLimit(Path justKept) {
        if (maxBytes <= 0) {
            return;
        }
        long total = 0;
        List<Path> bins = new ArrayList<>();
        try (Stream<Path> list = Files.list(dir)) {
            for (Path p : list.toList()) {
                String n = p.getFileName().toString();
                if (n.endsWith(".bin")) {
                    bins.add(p);
                    total += Files.size(p);
                }
            }
        } catch (IOException ignored) {
            return;
        }
        if (total <= maxBytes) {
            return;
        }
        bins.remove(justKept);
        bins.sort(Comparator.comparingLong(this::lastUsed));
        for (Path p : bins) {
            if (total <= maxBytes) {
                break;
            }
            try {
                long size = Files.size(p);
                String name = p.getFileName().toString().replace(".bin", "");
                if (Files.deleteIfExists(p)) {
                    deleteQuietly(dir.resolve(name + ".total"));
                    savedAt.remove(name);
                    total -= size;
                    Diag.log("relay", "buffer guardado removido para liberar espaço: " + name);
                }
            } catch (IOException ignored) {
            }
        }
    }

    private long lastUsed(Path p) {
        Long t = savedAt.get(p.getFileName().toString().replace(".bin", ""));
        if (t != null) {
            return t;
        }
        try {
            return Files.getLastModifiedTime(p).toMillis();
        } catch (IOException e) {
            return 0;
        }
    }

    private long readTotal(String name) {
        try {
            Path meta = dir.resolve(name + ".total");
            if (!Files.isRegularFile(meta)) {
                return 0;
            }
            return Math.max(0, Long.parseLong(Files.readString(meta, StandardCharsets.UTF_8).trim()));
        } catch (IOException | NumberFormatException e) {
            return 0;
        }
    }

    /** Arquivos temporários que sobraram de uma execução interrompida. */
    private void cleanOrphans() {
        try (Stream<Path> list = Files.list(dir)) {
            list.forEach(p -> {
                String n = p.getFileName().toString();
                if (n.endsWith(".part")) {
                    deleteQuietly(p);
                }
            });
        } catch (IOException ignored) {
        }
    }

    static String videoIdOf(String cacheKey) {
        int at = cacheKey.indexOf('@');
        return at > 0 ? cacheKey.substring(0, at) : cacheKey;
    }

    private static String videoIdOfFileName(String name) {
        int at = name.indexOf('@');
        return at > 0 ? name.substring(0, at) : null;
    }

    private static void deleteQuietly(Path p) {
        try {
            Files.deleteIfExists(p);
        } catch (IOException ignored) {
        }
    }

    @Override
    public void close() {
        // Os buffers guardados ficam no disco de propósito: é isso que deixa o
        // vídeo da Fila tocar de novo sem baixar tudo outra vez.
    }

    @Override
    public String toString() {
        return String.format(Locale.ROOT, "BufferStore[%d vídeo(s), %.1f MB]", count(), sizeBytes() / (1024.0 * 1024.0));
    }
}
