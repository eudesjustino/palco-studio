package br.com.palco.cache;

import br.com.palco.core.Diag;
import br.com.palco.media.ResolvedStream;
import br.com.palco.media.relay.MediaRelay;

import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.stream.Stream;

/**
 * Cache local de mídia do Palco (Fase C): o disco passa a ser a fonte da
 * verdade do que o aplicativo já tem dos vídeos.
 *
 * <p>Diferente do antigo {@code tmp/} (apagado a cada abertura e com um teto
 * fixo de 6 MB por pré-carga), este cache fica em
 * {@code <dados do usuário>/cache}, sobrevive ao fechamento do app e é
 * descrito por um manifesto ({@link CacheManifest}): para cada formato
 * ({@code videoId@altura}) sabe quantos bytes de vídeo e de áudio DASH estão
 * em disco, o tamanho total, se o vídeo está completo, quando foi usado e se
 * está fixado.</p>
 *
 * <p><b>Ciclo de vida de uma entrada</b></p>
 * <ul>
 *   <li><b>Pré-carga</b> ({@link #prefetch}): baixa em segundo plano o que
 *       corresponde a ~10 s de vídeo (ou o vídeo inteiro, quando pedido),
 *       retomando do ponto onde parou e atualizando o manifesto.</li>
 *   <li><b>Empréstimo</b> ({@link #lease}): quando o vídeo vai tocar, o relay
 *       retira os arquivos do cache (viram {@code .part} da sessão) e os usa
 *       como começo do buffer; ao fechar a sessão o que foi baixado volta ao
 *       cache ({@link Lease#put}).</li>
 *   <li><b>Limite de espaço</b> ({@link #enforceLimit}): acima do teto, os
 *       menos usados saem primeiro — nunca os fixados, os protegidos
 *       ({@link #PRIORITY_PROTECTED}) nem os que estão tocando.</li>
 * </ul>
 *
 * <p>Um "pino" ({@link #pin}) é a promessa de que o vídeo não sai do cache por
 * falta de espaço: é o que o "modo culto" usa para deixar a Fila inteira
 * pronta para tocar sem internet.</p>
 */
public final class MediaCache implements AutoCloseable {
    public static final long MB = 1024L * 1024L;
    /** Teto padrão do cache local (Administração → Cache local). */
    public static final long DEFAULT_MAX_BYTES = 2048L * MB;
    /** Segundos de vídeo que a pré-carga guarda por item (Administração → Cache local). */
    public static final int DEFAULT_PREFETCH_SECONDS = 10;
    /** Prioridade normal: pode sair para abrir espaço (LRU). */
    public static final int PRIORITY_NORMAL = 1;
    /** Protegido: não sai por falta de espaço, mas não é um pino. */
    public static final int PRIORITY_PROTECTED = 0;

    /** Piso da pré-carga por tempo: abaixo disto o relay não teria folga para abrir na hora. */
    static final long MIN_VIDEO_PREFETCH_BYTES = 2L * MB;
    /** Estimativa quando a duração do vídeo é desconhecida (≈ 12 Mbps de vídeo). */
    static final long ESTIMATE_VIDEO_BYTES_PER_SECOND = 1_500_000L;
    /** Áudio DASH (≈ 160 kbps) por segundo de pré-carga. */
    static final long ESTIMATE_AUDIO_BYTES_PER_SECOND = 20_000L;
    static final long MIN_AUDIO_PREFETCH_BYTES = 512L * 1024L;
    /** Folga sobre o tempo pedido: o buffer precisa andar à frente do player. */
    private static final double PREFETCH_HEADROOM = 1.25;
    private static final int CHUNK = 64 * 1024;
    private static final long LEASE_JOIN_MS = 1_500;

    /** Resultado de uma pré-carga. */
    public record PrefetchResult(long videoBytes, long audioBytes, long totalVideoBytes, long totalAudioBytes,
                                 boolean complete, boolean cancelled) {
        public static final PrefetchResult NOTHING = new PrefetchResult(0, 0, 0, 0, false, false);

        public long bytes() {
            return videoBytes + audioBytes;
        }
    }

    /** Uso do cache, para a Administração. */
    public record Stats(int videos, int entries, int complete, int pinned, int inUse, long bytes, long maxBytes) {
        public long freeBytes() {
            return Math.max(0, maxBytes - bytes);
        }
    }

    /** Metadados de uma entrada (o que não é número de bytes). */
    private record Meta(String videoId, String title, String quality, boolean hasAudio, int priority) {
    }

    private record TrackResult(long bytes, long total, boolean eof) {
    }

    /** Pré-carga em andamento numa chave (o relay pode interrompê-la para tocar). */
    private static final class Active {
        final AtomicBoolean cancelled = new AtomicBoolean();
        volatile InputStream in;
        volatile Thread thread;
    }

    private final Path dir;
    private final Path manifestFile;
    private final Object lock = new Object();
    private final Map<String, CacheEntry> entries = new LinkedHashMap<>();
    private final Set<String> pinnedVideos = new LinkedHashSet<>();
    private final Map<String, Lease> leases = new HashMap<>();
    private final Map<String, Active> activeByKey = new ConcurrentHashMap<>();
    private final AtomicLong leaseSeq = new AtomicLong();
    private final LongSupplier clock;
    private volatile long maxBytes;
    private volatile boolean closed;

    public MediaCache(Path dir, long maxBytes) {
        this(dir, maxBytes, System::currentTimeMillis);
    }

    public MediaCache(Path dir, long maxBytes, LongSupplier clock) {
        this.dir = dir;
        this.manifestFile = dir.resolve("manifest.json");
        this.maxBytes = Math.max(0, maxBytes);
        this.clock = clock == null ? System::currentTimeMillis : clock;
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            Diag.log("cache", "não consegui criar a pasta do cache " + dir + " (" + e.getMessage() + ")");
        }
        load();
    }

    public Path dir() {
        return dir;
    }

    public Path manifestFile() {
        return manifestFile;
    }

    public long maxBytes() {
        return maxBytes;
    }

    /** Novo teto de espaço: grava e já libera o que passou (respeitando pinos). */
    public void setMaxBytes(long bytes) {
        long value = Math.max(0, bytes);
        boolean changed = value != maxBytes;
        maxBytes = value;
        if (changed) {
            enforceLimit();
        }
    }

    // ------------------------------------------------------------------
    // Chaves e arquivos
    // ------------------------------------------------------------------

    /** Identificador do vídeo dentro da chave do stream ({@code videoId@altura}). */
    public static String videoIdOf(String key) {
        if (key == null) {
            return "";
        }
        int at = key.indexOf('@');
        return at > 0 ? key.substring(0, at) : key;
    }

    /** Rótulo de qualidade da chave ({@code 1080}, {@code 720@compat} → {@code 720p compat}). */
    public static String qualityOf(String key) {
        if (key == null) {
            return "";
        }
        int at = key.indexOf('@');
        if (at < 0 || at + 1 >= key.length()) {
            return "";
        }
        String q = key.substring(at + 1);
        boolean compat = q.endsWith("@compat");
        if (compat) {
            q = q.substring(0, q.length() - "@compat".length());
        }
        return q + "p" + (compat ? " compat" : "");
    }

    static String base(String key) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < key.length(); i++) {
            char c = key.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '@' || c == '.' || c == '_' || c == '-';
            sb.append(ok ? c : '_');
        }
        String s = sb.toString();
        if (s.length() > 80) {
            s = s.substring(0, 64) + "-" + Integer.toHexString(key.hashCode());
        }
        return s;
    }

    private Path bin(String key, String track) {
        return dir.resolve(base(key) + "-" + track + ".bin");
    }

    private Path part(String key, String track, long n) {
        return dir.resolve(base(key) + "-" + track + "." + n + ".part");
    }

    private static long sizeOf(Path p) {
        try {
            return p == null ? 0 : Files.size(p);
        } catch (IOException e) {
            return 0;
        }
    }

    private static void deleteQuietly(Path p) {
        if (p == null) {
            return;
        }
        try {
            Files.deleteIfExists(p);
        } catch (IOException ignored) {
        }
    }

    private static void closeQuietly(InputStream in) {
        if (in == null) {
            return;
        }
        try {
            in.close();
        } catch (IOException ignored) {
        }
    }

    // ------------------------------------------------------------------
    // Manifesto
    // ------------------------------------------------------------------

    private void load() {
        CacheManifest m = CacheManifest.load(manifestFile);
        synchronized (lock) {
            entries.clear();
            pinnedVideos.clear();
            pinnedVideos.addAll(m.pinned);
            Map<String, String> baseToKey = new HashMap<>();
            for (CacheEntry e : m.entries.values()) {
                if (e == null || e.key() == null || e.key().isBlank()) {
                    continue;
                }
                baseToKey.put(base(e.key()), e.key());
            }
            restoreParts(baseToKey);
            for (CacheEntry e : m.entries.values()) {
                if (e == null || e.key() == null || e.key().isBlank()) {
                    continue;
                }
                long vb = sizeOf(bin(e.key(), "v"));
                long ab = sizeOf(bin(e.key(), "a"));
                if (vb <= 0 && ab <= 0) {
                    continue;
                }
                CacheEntry fixed = e.withBytes(vb, ab)
                        .withMeta(e.videoId().isBlank() ? videoIdOf(e.key()) : e.videoId(), e.title(),
                                e.quality().isBlank() ? qualityOf(e.key()) : e.quality());
                entries.put(fixed.key(), fixed);
            }
            cleanOrphans();
            saveLocked();
        }
    }

    /**
     * Sessão interrompida (queda de energia, app morto no meio da reprodução):
     * os arquivos que estavam emprestados ({@code .part}) voltam a ser o cache
     * do vídeo, em vez de virarem lixo.
     */
    private void restoreParts(Map<String, String> baseToKey) {
        try (Stream<Path> list = Files.list(dir)) {
            for (Path p : list.toList()) {
                String name = p.getFileName().toString();
                if (!name.endsWith(".part")) {
                    continue;
                }
                String stem = name.substring(0, name.length() - ".part".length());
                int dot = stem.lastIndexOf('.');
                if (dot <= 0) {
                    deleteQuietly(p);
                    continue;
                }
                String rest = stem.substring(0, dot);
                String track = rest.endsWith("-v") ? "v" : rest.endsWith("-a") ? "a" : null;
                String baseName = track == null ? null : rest.substring(0, rest.length() - 2);
                String key = baseName == null ? null : baseToKey.get(baseName);
                if (key == null) {
                    deleteQuietly(p);
                    continue;
                }
                Path target = bin(key, track);
                try {
                    if (Files.exists(target)) {
                        deleteQuietly(p);
                    } else {
                        Files.move(p, target, StandardCopyOption.REPLACE_EXISTING);
                    }
                } catch (IOException e) {
                    deleteQuietly(p);
                }
            }
        } catch (IOException ignored) {
        }
    }

    /** Arquivos de cache que o manifesto não conhece (ou sobras de escrita) são apagados. */
    private void cleanOrphans() {
        Set<String> known = new LinkedHashSet<>();
        for (String key : entries.keySet()) {
            known.add(base(key) + "-v.bin");
            known.add(base(key) + "-a.bin");
        }
        try (Stream<Path> list = Files.list(dir)) {
            for (Path p : list.toList()) {
                String name = p.getFileName().toString();
                if (name.equals("manifest.json") || name.equals("manifest.json.tmp")) {
                    continue;
                }
                if ((name.endsWith(".bin") || name.endsWith(".part")) && !known.contains(name)) {
                    deleteQuietly(p);
                }
            }
        } catch (IOException ignored) {
        }
    }

    private void saveLocked() {
        CacheManifest m = new CacheManifest();
        m.entries = new LinkedHashMap<>(entries);
        m.pinned = new LinkedHashSet<>(pinnedVideos);
        m.save(manifestFile);
    }

    // ------------------------------------------------------------------
    // Consulta
    // ------------------------------------------------------------------

    public CacheEntry entry(String key) {
        if (key == null) {
            return null;
        }
        synchronized (lock) {
            return entries.get(key);
        }
    }

    public List<CacheEntry> entries() {
        synchronized (lock) {
            return new ArrayList<>(entries.values());
        }
    }

    /** Há algo em disco (pré-carga ou vídeo completo) para a chave? */
    public boolean has(String key) {
        CacheEntry e = entry(key);
        return e != null && e.bytes() > 0;
    }

    /** A melhor entrada de um vídeo: completo primeiro, depois a que tem mais bytes. */
    public CacheEntry bestFor(String videoId) {
        if (videoId == null || videoId.isBlank()) {
            return null;
        }
        CacheEntry best = null;
        synchronized (lock) {
            for (CacheEntry e : entries.values()) {
                if (!videoId.equals(e.videoId())) {
                    continue;
                }
                if (best == null || better(e, best)) {
                    best = e;
                }
            }
        }
        return best;
    }

    private static boolean better(CacheEntry a, CacheEntry b) {
        if (a.complete() != b.complete()) {
            return a.complete();
        }
        return a.bytes() > b.bytes();
    }

    /** O vídeo inteiro (vídeo + áudio) já está no cache? */
    public boolean isComplete(String videoId) {
        CacheEntry e = bestFor(videoId);
        return e != null && e.complete();
    }

    public Stats stats() {
        synchronized (lock) {
            long bytes = 0;
            int complete = 0;
            Set<String> videos = new LinkedHashSet<>();
            for (CacheEntry e : entries.values()) {
                bytes += e.bytes();
                if (e.complete()) {
                    complete++;
                }
                if (!e.videoId().isEmpty()) {
                    videos.add(e.videoId());
                }
            }
            int pinnedCount = 0;
            for (String id : pinnedVideos) {
                if (videos.contains(id)) {
                    pinnedCount++;
                }
            }
            return new Stats(videos.size(), entries.size(), complete, pinnedCount, leases.size(), bytes, maxBytes);
        }
    }

    // ------------------------------------------------------------------
    // Pinos e prioridade
    // ------------------------------------------------------------------

    /** Fixa (ou solta) um vídeo: fixado nunca sai do cache por falta de espaço. */
    public boolean pin(String videoId, boolean pinned) {
        if (videoId == null || videoId.isBlank()) {
            return false;
        }
        boolean changed;
        synchronized (lock) {
            changed = pinned ? pinnedVideos.add(videoId) : pinnedVideos.remove(videoId);
            if (changed) {
                saveLocked();
            }
        }
        if (changed && !pinned) {
            enforceLimit();
        }
        return changed;
    }

    public boolean pinned(String videoId) {
        if (videoId == null) {
            return false;
        }
        synchronized (lock) {
            return pinnedVideos.contains(videoId);
        }
    }

    public Set<String> pinnedVideos() {
        synchronized (lock) {
            return new LinkedHashSet<>(pinnedVideos);
        }
    }

    /** Prioridade de saída (0 = protegido, 1 = normal) para todas as entradas do vídeo. */
    public int setPriority(String videoId, int priority) {
        if (videoId == null || videoId.isBlank()) {
            return 0;
        }
        int value = Math.max(0, priority);
        int changed = 0;
        synchronized (lock) {
            for (CacheEntry e : new ArrayList<>(entries.values())) {
                if (videoId.equals(e.videoId()) && e.priority() != value) {
                    entries.put(e.key(), e.withPriority(value));
                    changed++;
                }
            }
            if (changed > 0) {
                saveLocked();
            }
        }
        if (changed > 0 && value > 0) {
            enforceLimit();
        }
        return changed;
    }

    // ------------------------------------------------------------------
    // Empréstimo (relay)
    // ------------------------------------------------------------------

    /**
     * Reserva o que houver em disco para a chave ({@code videoId@altura}): os
     * arquivos do cache viram arquivos da sessão ({@code .part}) e voltam ao
     * cache quando a sessão fechar ({@link Lease#put}). Interrompe uma
     * pré-carga em andamento na mesma chave (o que já foi baixado é
     * aproveitado). Devolve sempre um contrato — mesmo sem nada em disco —
     * para a sessão guardar o que baixar; {@code null} só se o cache estiver
     * fechado.
     */
    public Lease lease(String key) {
        if (key == null || key.isBlank() || closed) {
            return null;
        }
        Active active = activeByKey.get(key);
        if (active != null) {
            // A pré-carga da mesma chave para de escrever e guarda o que baixou.
            active.cancelled.set(true);
            closeQuietly(active.in);
            Thread t = active.thread;
            if (t != null && t != Thread.currentThread()) {
                try {
                    t.join(LEASE_JOIN_MS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        Lease lease = new Lease(key);
        synchronized (lock) {
            long now = clock.getAsLong();
            CacheEntry old = entries.get(key);
            Path v = bin(key, "v");
            Path a = bin(key, "a");
            long vb = sizeOf(v);
            long ab = sizeOf(a);
            if (old != null && old.totalVideoBytes() > 0 && vb > old.totalVideoBytes()) {
                deleteQuietly(v);
                vb = 0;
            }
            if (old != null && old.totalAudioBytes() > 0 && ab > old.totalAudioBytes()) {
                deleteQuietly(a);
                ab = 0;
            }
            long n = leaseSeq.incrementAndGet();
            Path vp = part(key, "v", n);
            Path ap = part(key, "a", n);
            try {
                if (vb > 0) {
                    Files.move(v, vp, StandardCopyOption.REPLACE_EXISTING);
                }
                if (ab > 0) {
                    Files.move(a, ap, StandardCopyOption.REPLACE_EXISTING);
                }
            } catch (IOException e) {
                // Windows: o arquivo ainda está aberto (pré-carga presa numa leitura).
                // O vídeo toca do zero; a pré-carga termina e devolve os bytes ao cache.
                Diag.log("cache", "cache local: não consegui emprestar " + key + " (" + e.getMessage() + ") — tocando do zero");
                if (Files.exists(vp)) {
                    try {
                        Files.move(vp, v, StandardCopyOption.REPLACE_EXISTING);
                    } catch (IOException ignored) {
                    }
                }
                vb = 0;
                ab = 0;
            }
            lease.video = vb > 0 ? vp : null;
            lease.audio = ab > 0 ? ap : null;
            lease.videoBytes = vb;
            lease.audioBytes = ab;
            if (old != null) {
                lease.videoId = old.videoId().isBlank() ? videoIdOf(key) : old.videoId();
                lease.title = old.title();
                lease.quality = old.quality().isBlank() ? qualityOf(key) : old.quality();
                lease.totalVideo = old.totalVideoBytes();
                lease.totalAudio = old.totalAudioBytes();
                lease.expectAudio = old.hasAudio();
                lease.priority = old.priority();
                entries.put(key, old.used(now).withBytes(vb, ab));
            } else {
                lease.videoId = videoIdOf(key);
                lease.quality = qualityOf(key);
                entries.put(key, new CacheEntry(key, lease.videoId, "", lease.quality, vb, ab, 0, 0, false, false,
                        PRIORITY_NORMAL, now, now, 1));
            }
            leases.put(key, lease);
            saveLocked();
        }
        return lease;
    }

    /**
     * O que a sessão do relay está usando do cache: caminhos dos arquivos
     * emprestados (ou {@code null}) e quanto havia em cada um.
     */
    public final class Lease implements AutoCloseable {
        private final String key;
        private Path video;
        private Path audio;
        private long videoBytes;
        private long audioBytes;
        private long totalVideo;
        private long totalAudio;
        private String videoId = "";
        private String title = "";
        private String quality = "";
        private int priority = PRIORITY_NORMAL;
        private boolean expectAudio;
        private boolean storedVideo;
        private boolean storedAudio;
        private boolean released;

        private Lease(String key) {
            this.key = key;
        }

        public String key() {
            return key;
        }

        /** Arquivo de vídeo emprestado (para o relay adotar como começo do buffer), ou {@code null}. */
        public Path video() {
            return video;
        }

        public Path audio() {
            return audio;
        }

        public long videoBytes() {
            return videoBytes;
        }

        public long audioBytes() {
            return audioBytes;
        }

        public long totalVideo() {
            return totalVideo;
        }

        public long totalAudio() {
            return totalAudio;
        }

        public boolean hasSeed() {
            return video != null || audio != null;
        }

        /** O stream tem faixa de áudio separada (DASH)? Vale para saber se está completo. */
        public Lease expectAudio(boolean value) {
            this.expectAudio = value;
            return this;
        }

        /** Nome do vídeo e qualidade para o manifesto (Administração). */
        public Lease describe(String id, String titulo, String qual) {
            if (id != null && !id.isBlank()) {
                this.videoId = id;
            }
            if (titulo != null && !titulo.isBlank()) {
                this.title = titulo;
            }
            if (qual != null && !qual.isBlank()) {
                this.quality = qual;
            }
            return this;
        }

        /**
         * Devolve ao cache o arquivo de uma faixa ({@code "v"} ou {@code "a"}) com
         * o que a sessão baixou. Arquivo vazio ou inaproveitável é apagado.
         */
        public void put(String track, Path file, long total) {
            boolean videoTrack = !"a".equals(track);
            synchronized (lock) {
                if (released || closed) {
                    deleteQuietly(file);
                    return;
                }
                long size = sizeOf(file);
                if (size <= 0) {
                    deleteQuietly(file);
                    return;
                }
                Path target = bin(key, videoTrack ? "v" : "a");
                try {
                    Files.move(file, target, StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException e) {
                    Diag.log("cache", "cache local: não consegui guardar " + key + " (" + track + "): " + e.getMessage());
                    deleteQuietly(file);
                    return;
                }
                long t = total > 0 ? total : (videoTrack ? totalVideo : totalAudio);
                if (videoTrack) {
                    video = target;
                    videoBytes = size;
                    if (t > 0) {
                        totalVideo = t;
                    }
                    storedVideo = true;
                } else {
                    audio = target;
                    audioBytes = size;
                    if (t > 0) {
                        totalAudio = t;
                    }
                    storedAudio = true;
                }
            }
        }

        @Override
        public void close() {
            release();
        }

        /** Fecha o empréstimo: o que voltou fica no manifesto; o resto é descartado. */
        public void release() {
            synchronized (lock) {
                if (released) {
                    return;
                }
                released = true;
                leases.remove(key, this);
                if (video != null && !storedVideo) {
                    deleteQuietly(video);
                }
                if (audio != null && !storedAudio) {
                    deleteQuietly(audio);
                }
                if (closed) {
                    return;
                }
                if (!storedVideo) {
                    videoBytes = 0;
                }
                if (!storedAudio) {
                    audioBytes = 0;
                }
                long now = clock.getAsLong();
                if (videoBytes > 0 || audioBytes > 0) {
                    CacheEntry old = entries.get(key);
                    entries.put(key, entryLocked(old, now));
                } else if (entries.containsKey(key)) {
                    CacheEntry old = entries.get(key);
                    if (old.bytes() > 0) {
                        entries.remove(key);
                    }
                }
                saveLocked();
            }
            enforceLimit();
        }

        private CacheEntry entryLocked(CacheEntry old, long now) {
            long tv = totalVideo > 0 ? totalVideo : (old != null ? old.totalVideoBytes() : 0);
            long ta = totalAudio > 0 ? totalAudio : (old != null ? old.totalAudioBytes() : 0);
            boolean hasAudio = expectAudio || (old != null && old.hasAudio()) || audioBytes > 0;
            boolean videoDone = tv > 0 && videoBytes >= tv;
            boolean audioDone = !hasAudio || (ta > 0 && audioBytes >= ta);
            boolean complete = videoDone && audioDone;
            if (!complete && old != null && old.complete() && videoBytes >= old.videoBytes() && audioBytes >= old.audioBytes()) {
                complete = true;
            }
            String id = videoId.isBlank() ? (old != null && !old.videoId().isBlank() ? old.videoId() : videoIdOf(key)) : videoId;
            String ti = title.isBlank() ? (old != null ? old.title() : "") : title;
            String qu = quality.isBlank() ? (old != null && !old.quality().isBlank() ? old.quality() : qualityOf(key)) : quality;
            return new CacheEntry(key, id, ti, qu, videoBytes, audioBytes, tv, ta, hasAudio, complete,
                    old != null ? old.priority() : priority, old != null ? old.addedAt() : now,
                    old != null ? old.lastUsedAt() : now, old != null ? old.hits() : 0);
        }
    }

    // ------------------------------------------------------------------
    // Pré-carga
    // ------------------------------------------------------------------

    /**
     * Quanto baixar de vídeo para ter {@code seconds} de reprodução: a fração
     * do tempo sobre a duração (com folga), limitada ao tamanho do arquivo.
     * Sem duração conhecida, usa a estimativa de bitrate.
     */
    public static long bytesForSeconds(long totalBytes, long durationSeconds, long seconds) {
        long s = Math.max(1, seconds);
        if (totalBytes > 0 && durationSeconds > 0) {
            long b = (long) Math.ceil(totalBytes * (double) s / (double) durationSeconds * PREFETCH_HEADROOM);
            return Math.max(Math.min(totalBytes, MIN_VIDEO_PREFETCH_BYTES), Math.min(totalBytes, b));
        }
        return Math.max(MIN_VIDEO_PREFETCH_BYTES, ESTIMATE_VIDEO_BYTES_PER_SECOND * s);
    }

    /** O mesmo cálculo para a faixa de áudio (DASH). */
    public static long audioBytesForSeconds(long totalBytes, long durationSeconds, long seconds) {
        long s = Math.max(1, seconds);
        long b = ESTIMATE_AUDIO_BYTES_PER_SECOND * s;
        if (totalBytes > 0 && durationSeconds > 0) {
            b = (long) Math.ceil(totalBytes * (double) s / (double) durationSeconds * PREFETCH_HEADROOM);
        }
        if (totalBytes > 0) {
            return Math.min(totalBytes, Math.max(Math.min(totalBytes, MIN_AUDIO_PREFETCH_BYTES), b));
        }
        return Math.max(MIN_AUDIO_PREFETCH_BYTES, b);
    }

    /**
     * Pré-carga de um stream no cache local. Com {@code full=false} baixa o que
     * corresponde a {@code seconds} de vídeo (e de áudio); com {@code full=true}
     * baixa o vídeo inteiro. Retoma do que já existe em disco e atualiza o
     * manifesto durante o download. {@code timeoutMs <= 0} = sem prazo (o
     * download só para se for cancelado). {@code cancelled} é consultado a cada
     * bloco (item que saiu da Fila, app fechando).
     */
    public PrefetchResult prefetch(String key, String title, ResolvedStream stream, long durationSeconds,
                                   long seconds, boolean full, int priority, long timeoutMs,
                                   BooleanSupplier cancelled) {
        if (closed || key == null || key.isBlank() || stream == null || stream.local()
                || stream.mediaUrl() == null || stream.mediaUrl().isBlank()) {
            return PrefetchResult.NOTHING;
        }
        boolean hasAudio = stream.hasAudio();
        Active active = new Active();
        if (activeByKey.putIfAbsent(key, active) != null) {
            return PrefetchResult.NOTHING; // outra thread já cuida desta chave
        }
        long deadline = timeoutMs > 0 ? System.currentTimeMillis() + timeoutMs : Long.MAX_VALUE;
        BooleanSupplier stop = () -> active.cancelled.get() || closed || (cancelled != null && cancelled.getAsBoolean());
        Meta meta = new Meta(videoIdOf(key), title == null ? "" : title, qualityOf(key), hasAudio, Math.max(0, priority));
        try {
            synchronized (lock) {
                if (leases.containsKey(key)) {
                    return PrefetchResult.NOTHING; // tocando agora: o relay cuida
                }
                CacheEntry e = entries.get(key);
                if (e != null && e.complete()) {
                    return new PrefetchResult(e.videoBytes(), e.audioBytes(), e.totalVideoBytes(), e.totalAudioBytes(),
                            true, false);
                }
            }
            long knownVideo = stream.totalBytes();
            long targetVideo = full ? Long.MAX_VALUE : bytesForSeconds(knownVideo, durationSeconds, seconds);
            downloadTrack(key, "v", stream.mediaUrl(), stream.mediaAlternates(),
                    MediaRelay.headersFor(stream, false), targetVideo, knownVideo, active, stop, deadline, meta);
            if (hasAudio && !stop.getAsBoolean()) {
                long targetAudio = full ? Long.MAX_VALUE : audioBytesForSeconds(0, durationSeconds, seconds);
                downloadTrack(key, "a", stream.audioUrl(), stream.audioAlternates(),
                        MediaRelay.headersFor(stream, true), targetAudio, 0, active, stop, deadline, meta);
            }
            synchronized (lock) {
                CacheEntry e = entries.get(key);
                if (e == null) {
                    return PrefetchResult.NOTHING;
                }
                saveLocked();
                boolean complete = e.complete() && !leases.containsKey(key);
                return new PrefetchResult(e.videoBytes(), e.audioBytes(), e.totalVideoBytes(), e.totalAudioBytes(),
                        complete, stop.getAsBoolean());
            }
        } finally {
            activeByKey.remove(key, active);
        }
    }

    private void noteProgress(String key, String track, long written, long total, Meta meta, boolean eof) {
        synchronized (lock) {
            if (closed || leases.containsKey(key)) {
                return;
            }
            CacheEntry e = entries.get(key);
            long now = clock.getAsLong();
            long vb = e != null ? e.videoBytes() : 0;
            long ab = e != null ? e.audioBytes() : 0;
            long tv = e != null ? e.totalVideoBytes() : 0;
            long ta = e != null ? e.totalAudioBytes() : 0;
            boolean hasAudio = meta.hasAudio() || (e != null && e.hasAudio());
            boolean complete = e != null && e.complete();
            if ("v".equals(track)) {
                vb = written;
                if (total > 0) {
                    tv = total;
                }
                if (eof && tv <= 0) {
                    tv = vb;
                }
            } else {
                ab = written;
                if (total > 0) {
                    ta = total;
                }
                if (eof && ta <= 0) {
                    ta = ab;
                }
            }
            boolean videoDone = tv > 0 ? vb >= tv : ("v".equals(track) && eof && vb > 0);
            boolean audioDone = !hasAudio || (ta > 0 ? ab >= ta : ("a".equals(track) && eof && ab > 0));
            complete = complete || (videoDone && audioDone);
            String title = e != null && !e.title().isBlank() ? e.title() : meta.title();
            entries.put(key, new CacheEntry(key, meta.videoId(), title, meta.quality(), vb, ab, tv, ta, hasAudio,
                    complete, e != null ? e.priority() : meta.priority(), e != null ? e.addedAt() : now,
                    e != null ? e.lastUsedAt() : now, e != null ? e.hits() : 0));
        }
    }

    private TrackResult downloadTrack(String key, String track, String mainUrl, List<String> alternates,
                                      Map<String, String> headers, long target, long knownTotal, Active active,
                                      BooleanSupplier stop, long deadline, Meta meta) {
        Path file = bin(key, track);
        long have = sizeOf(file);
        if (knownTotal > 0 && have > knownTotal) {
            deleteQuietly(file);
            have = 0;
        }
        if (have > 0 && knownTotal > 0 && have >= knownTotal) {
            noteProgress(key, track, have, knownTotal, meta, true);
            return new TrackResult(have, knownTotal, true);
        }
        if (have >= target) {
            noteProgress(key, track, have, knownTotal, meta, false);
            return new TrackResult(have, knownTotal, false);
        }
        List<String> urls = new ArrayList<>();
        if (mainUrl != null && !mainUrl.isBlank()) {
            urls.add(mainUrl);
        }
        if (alternates != null) {
            for (String u : alternates) {
                if (u != null && !u.isBlank() && !urls.contains(u)) {
                    urls.add(u);
                }
            }
        }
        active.thread = Thread.currentThread();
        Exception last = null;
        long written = have;
        long total = knownTotal;
        try {
            for (String url : urls) {
                if (stop.getAsBoolean() || System.currentTimeMillis() >= deadline) {
                    break;
                }
                HttpURLConnection conn = null;
                try {
                    conn = (HttpURLConnection) URI.create(url).toURL().openConnection();
                    conn.setConnectTimeout(8_000);
                    conn.setReadTimeout(10_000);
                    applyHeaders(conn, headers);
                    long lastByte = target == Long.MAX_VALUE ? -1 : Math.max(have, target - 1);
                    conn.setRequestProperty("Range", "bytes=" + have + "-" + (lastByte >= 0 ? Long.toString(lastByte) : ""));
                    conn.setRequestProperty("Accept-Encoding", "identity");
                    int code = conn.getResponseCode();
                    boolean append = have > 0;
                    if (code == 416) {
                        // O servidor já não tem mais bytes além dos que temos.
                        long t = Math.max(have, parseTotal(conn.getHeaderField("Content-Range")));
                        noteProgress(key, track, t, t, meta, true);
                        return new TrackResult(t, t, true);
                    }
                    if (code == 200) {
                        if (have > 0) {
                            have = 0; // o servidor ignorou o Range: recomeça do zero
                            append = false;
                        }
                        long cl = conn.getContentLengthLong();
                        if (cl > 0) {
                            total = cl;
                        }
                    } else if (code == 206) {
                        long t = parseTotal(conn.getHeaderField("Content-Range"));
                        if (t > 0) {
                            total = t;
                        }
                    } else {
                        last = new IOException("HTTP " + code);
                        continue; // tenta o próximo endereço alternativo
                    }
                    written = have;
                    boolean eof = false;
                    try (InputStream in = conn.getInputStream();
                         RandomAccessFile raf = new RandomAccessFile(file.toFile(), "rw")) {
                        if (append) {
                            raf.seek(have);
                        } else {
                            raf.setLength(0);
                        }
                        active.in = in;
                        active.thread = Thread.currentThread();
                        byte[] buf = new byte[CHUNK];
                        long lastNote = System.currentTimeMillis();
                        while (true) {
                            if (stop.getAsBoolean() || System.currentTimeMillis() >= deadline) {
                                break;
                            }
                            long left = target - written;
                            if (left <= 0) {
                                break;
                            }
                            int n = in.read(buf, 0, (int) Math.min(buf.length, left));
                            if (n < 0) {
                                eof = true;
                                break;
                            }
                            boolean leaseWait = false;
                            synchronized (lock) {
                                if (stop.getAsBoolean() || closed || leases.containsKey(key)) {
                                    leaseWait = true;
                                } else {
                                    raf.write(buf, 0, n);
                                    written += n;
                                    if (System.currentTimeMillis() - lastNote >= 250) {
                                        noteProgress(key, track, written, total, meta, false);
                                        lastNote = System.currentTimeMillis();
                                    }
                                }
                            }
                            if (leaseWait) {
                                break;
                            }
                        }
                    } finally {
                        active.in = null;
                    }
                    noteProgress(key, track, written, total, meta, eof);
                    return new TrackResult(written, total > 0 ? total : written, eof);
                } catch (Exception ex) {
                    last = ex;
                    have = Math.max(have, written);
                    if (stop.getAsBoolean() || System.currentTimeMillis() >= deadline) {
                        break;
                    }
                } finally {
                    if (conn != null) {
                        conn.disconnect();
                    }
                }
            }
        } finally {
            active.in = null;
            active.thread = null;
        }
        if (last != null && !stop.getAsBoolean()) {
            Diag.log("cache", "cache local: pré-carga de " + key + " (" + track + ") parou (" + last.getMessage() + ")");
        }
        noteProgress(key, track, written, total, meta, false);
        return new TrackResult(written, total, false);
    }

    private static void applyHeaders(HttpURLConnection conn, Map<String, String> headers) {
        if (headers != null) {
            for (Map.Entry<String, String> h : headers.entrySet()) {
                if (h.getKey() == null || h.getValue() == null) {
                    continue;
                }
                String name = h.getKey().trim();
                if (name.isEmpty() || "host".equalsIgnoreCase(name) || "connection".equalsIgnoreCase(name)
                        || "content-length".equalsIgnoreCase(name) || "range".equalsIgnoreCase(name)
                        || "accept-encoding".equalsIgnoreCase(name)) {
                    continue;
                }
                conn.setRequestProperty(name, h.getValue());
            }
        }
        if (conn.getRequestProperty("User-Agent") == null) {
            conn.setRequestProperty("User-Agent", MediaRelay.BROWSER_USER_AGENT);
        }
        if (conn.getRequestProperty("Referer") == null) {
            conn.setRequestProperty("Referer", MediaRelay.YOUTUBE_REFERRER);
        }
    }

    /** {@code bytes 0-99/12345} → 12345; {@code *} ou ausente → 0. */
    static long parseTotal(String contentRange) {
        if (contentRange == null) {
            return 0;
        }
        int slash = contentRange.lastIndexOf('/');
        if (slash < 0 || slash + 1 >= contentRange.length()) {
            return 0;
        }
        try {
            return Long.parseLong(contentRange.substring(slash + 1).trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    // ------------------------------------------------------------------
    // Remoção e limite de espaço
    // ------------------------------------------------------------------

    /** Cancela a pré-carga da chave (se houver) e espera ela soltar os arquivos. */
    private void cancelActive(String key) {
        Active a = activeByKey.get(key);
        if (a == null) {
            return;
        }
        a.cancelled.set(true);
        closeQuietly(a.in);
        Thread t = a.thread;
        if (t != null && t != Thread.currentThread()) {
            try {
                t.join(LEASE_JOIN_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** Apaga do cache tudo de um vídeo (todos os formatos). Devolve os bytes liberados. */
    public long removeVideo(String videoId) {
        if (videoId == null || videoId.isBlank()) {
            return 0;
        }
        List<String> keys = new ArrayList<>();
        synchronized (lock) {
            for (CacheEntry e : entries.values()) {
                if (videoId.equals(e.videoId()) || videoIdOf(e.key()).equals(videoId)) {
                    keys.add(e.key());
                }
            }
        }
        long freed = 0;
        for (String key : keys) {
            cancelActive(key);
            synchronized (lock) {
                if (leases.containsKey(key)) {
                    continue; // tocando agora: sai quando a sessão fechar
                }
                CacheEntry e = entries.remove(key);
                if (e != null) {
                    deleteQuietly(bin(key, "v"));
                    deleteQuietly(bin(key, "a"));
                    freed += e.bytes();
                }
            }
        }
        if (freed > 0) {
            synchronized (lock) {
                saveLocked();
            }
            Diag.log("cache", "cache local: " + videoId + " removido (" + (freed / MB) + " MB)");
        }
        return freed;
    }

    /**
     * Limpa o cache. Com {@code keepPinned=true} os vídeos fixados ficam (e o
     * que está tocando também). Devolve os bytes liberados.
     */
    public long clear(boolean keepPinned) {
        List<String> keys = new ArrayList<>();
        synchronized (lock) {
            for (CacheEntry e : entries.values()) {
                if (keepPinned && (pinnedVideos.contains(e.videoId()) || pinnedVideos.contains(videoIdOf(e.key())))) {
                    continue;
                }
                keys.add(e.key());
            }
        }
        long freed = 0;
        for (String key : keys) {
            cancelActive(key);
            synchronized (lock) {
                if (leases.containsKey(key)) {
                    continue;
                }
                CacheEntry e = entries.remove(key);
                if (e != null) {
                    deleteQuietly(bin(key, "v"));
                    deleteQuietly(bin(key, "a"));
                    freed += e.bytes();
                }
            }
        }
        synchronized (lock) {
            saveLocked();
        }
        if (freed > 0) {
            Diag.log("cache", "cache local: limpeza liberou " + (freed / MB) + " MB"
                    + (keepPinned ? " (fixados mantidos)" : ""));
        }
        return freed;
    }

    /**
     * Faz o cache caber no teto: sai primeiro o usado há mais tempo (LRU),
     * nunca os fixados, os protegidos nem o que está tocando. Devolve os bytes
     * liberados.
     */
    public long enforceLimit() {
        long freed = 0;
        synchronized (lock) {
            long total = 0;
            for (CacheEntry e : entries.values()) {
                total += e.bytes();
            }
            if (total <= maxBytes) {
                return 0;
            }
            List<CacheEntry> candidates = new ArrayList<>();
            for (CacheEntry e : entries.values()) {
                if (pinnedVideos.contains(e.videoId()) || pinnedVideos.contains(videoIdOf(e.key()))) {
                    continue;
                }
                if (e.priority() <= PRIORITY_PROTECTED || leases.containsKey(e.key())) {
                    continue;
                }
                candidates.add(e);
            }
            candidates.sort(Comparator.comparingLong(CacheEntry::lastUsedAt).thenComparingLong(CacheEntry::addedAt));
            for (CacheEntry e : candidates) {
                if (total <= maxBytes) {
                    break;
                }
                cancelActiveQuiet(e.key());
                if (leases.containsKey(e.key())) {
                    continue;
                }
                CacheEntry cur = entries.remove(e.key());
                if (cur == null) {
                    continue;
                }
                deleteQuietly(bin(e.key(), "v"));
                deleteQuietly(bin(e.key(), "a"));
                total -= cur.bytes();
                freed += cur.bytes();
                Diag.log("cache", "cache local: " + e.key() + " saiu para abrir espaço (" + (cur.bytes() / MB) + " MB)");
            }
            if (freed > 0) {
                saveLocked();
            }
        }
        return freed;
    }

    private void cancelActiveQuiet(String key) {
        Active a = activeByKey.get(key);
        if (a != null) {
            a.cancelled.set(true);
            closeQuietly(a.in);
        }
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        for (Active a : activeByKey.values()) {
            a.cancelled.set(true);
            closeQuietly(a.in);
        }
        for (Active a : activeByKey.values()) {
            Thread t = a.thread;
            if (t != null && t != Thread.currentThread()) {
                try {
                    t.join(800);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        synchronized (lock) {
            saveLocked();
        }
    }

    @Override
    public String toString() {
        Stats s = stats();
        return String.format(Locale.ROOT, "MediaCache[%d vídeos, %d MB de %d MB, %d completos]",
                s.videos(), s.bytes() / MB, s.maxBytes() / MB, s.complete());
    }
}
