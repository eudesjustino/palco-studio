package br.com.palco.media;

import br.com.palco.core.AppSettings;
import br.com.palco.core.ProcessRunner;
import br.com.palco.core.ProcessResult;
import br.com.palco.domain.DownloadRecord;
import br.com.palco.domain.Video;
import br.com.palco.download.DownloadStore;
import br.com.palco.ytdlp.YtDlp;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Resolve a mídia de um vídeo:
 * 1. se já foi baixado, usa o arquivo local (padrão para vídeos baixados);
 * 2. caso contrário, resolve uma URL temporária via yt-dlp para tocar online.
 *
 * Para abrir mais rápido, a resolução prefere um único arquivo MP4 progressivo
 * (áudio e vídeo juntos, sem segundo stream) e chamadas simultâneas para o
 * mesmo vídeo compartilham o mesmo processo do yt-dlp.
 *
 * <p>Junto com o endereço principal, uma segunda chamada em paralelo pede ao
 * yt-dlp o MESMO formato em outro contêiner/codec (por exemplo 1080p VP9/WebM
 * quando o principal é 1080p H.264/MP4). Esses endereços alternativos ficam
 * guardados no {@link ResolvedStream}: se o servidor recusar o principal
 * (403/410) ou a conexão cair, o relay troca para o alternativo sem trocar de
 * formato nem de qualidade.</p>
 */
public final class YtDlpStreamResolver implements StreamResolver {
    private static final long CACHE_TTL_MS = Duration.ofMinutes(8).toMillis();
    private static final Duration TIMEOUT = Duration.ofSeconds(45);
    /** Quanto esperar pelo formato alternativo (roda em paralelo; não atrasa o início). */
    private static final long ALTERNATE_GRACE_MS = 900;
    /** Executor das chamadas em paralelo (threads virtuais). */
    private static final ExecutorService PARALLEL = Executors.newVirtualThreadPerTaskExecutor();

    private record CachedUrls(String mediaUrl, String audioUrl, long totalBytes, long resolvedAt,
                              List<String> mediaAlternates, List<String> audioAlternates) {
        boolean valid() {
            return System.currentTimeMillis() - resolvedAt < CACHE_TTL_MS;
        }

        ResolvedStream toStream(Video video, String cacheKey) {
            return new ResolvedStream(mediaUrl, audioUrl, null, video.title, totalBytes, cacheKey,
                    mediaAlternates, audioAlternates);
        }
    }

    private final YtDlp ytDlp;
    private final DownloadStore downloadStore;
    private final Supplier<AppSettings> settings;
    private final Map<String, CachedUrls> cache = new ConcurrentHashMap<>();
    private final Map<String, Pending> inflight = new ConcurrentHashMap<>();

    /**
     * Resolução em andamento para uma chave. {@code waiters} conta quantos
     * pedidos estão esperando por ela: o processo do yt-dlp só é cancelado
     * quando quem pediu foi substituído e ninguém mais está esperando (se o
     * show e a prévia pediram o mesmo vídeo, a resolução continua para o outro).
     */
    private static final class Pending {
        final CompletableFuture<ResolvedStream> future = new CompletableFuture<>();
        final AtomicInteger waiters = new AtomicInteger(1);
    }

    public YtDlpStreamResolver(YtDlp ytDlp, DownloadStore downloadStore, Supplier<AppSettings> settings) {
        this.ytDlp = ytDlp;
        this.downloadStore = downloadStore;
        this.settings = settings;
    }

    @Override
    public ResolvedStream resolve(Video video) {
        return resolveInternal(video, false, () -> false, 0);
    }

    @Override
    public ResolvedStream resolve(Video video, BooleanSupplier cancelled) {
        return resolveInternal(video, false, cancelled, 0);
    }

    /**
     * Perfil "compatível": pede ao yt-dlp um único arquivo MP4 progressivo com
     * H.264 + AAC (até 720p, o máximo que o YouTube oferece assim). É o formato
     * que o VLC 3 abre com mais facilidade — sem DASH em dois streams e sem
     * codecs novos (VP9/AV1) —, usado quando o VLC recusa o stream padrão.
     */
    @Override
    public ResolvedStream resolveCompatible(Video video) {
        return resolveInternal(video, true, () -> false, 0);
    }

    @Override
    public ResolvedStream resolveCompatible(Video video, BooleanSupplier cancelled) {
        return resolveInternal(video, true, cancelled, 0);
    }

    /** Qualidade limitada a {@code maxHeight} pixels (qualidade adaptativa do show/prévia). */
    @Override
    public ResolvedStream resolveQuality(Video video, int maxHeight, BooleanSupplier cancelled) {
        return resolveInternal(video, false, cancelled, Math.max(144, maxHeight));
    }

    private ResolvedStream resolveInternal(Video video, boolean compatible, BooleanSupplier cancelled, int maxHeightOverride) {
        if (cancelled.getAsBoolean()) {
            throw new ProcessRunner.CancelledException();
        }
        if (video.isLocalFile()) {
            // Arquivo do próprio computador: toca direto do disco, sem internet.
            Path file = Path.of(video.localPath);
            if (!Files.isReadable(file)) {
                throw new StreamResolutionException("Arquivo não encontrado ou sem permissão de leitura: "
                        + file.getFileName());
            }
            return ResolvedStream.local(file, video.title);
        }
        Optional<DownloadRecord> local = downloadStore.find(video.id);
        if (local.isPresent()) {
            return ResolvedStream.local(Path.of(local.get().path), video.title);
        }

        int maxHeight = maxHeightOverride > 0 ? maxHeightOverride : settings.get().maxHeight;
        String key = cacheKey(video.id, maxHeight, compatible);
        CachedUrls cached = cache.get(key);
        if (cached != null && cached.valid()) {
            return cached.toStream(video, key);
        }

        Pending created = new Pending();
        Pending existing = inflight.putIfAbsent(key, created);
        if (existing != null) {
            existing.waiters.incrementAndGet();
            return awaitShared(existing.future);
        }
        try {
            // Só cancela o processo do yt-dlp se este pedido foi descartado e
            // ninguém mais está esperando pela mesma resolução.
            BooleanSupplier cancelProcess = () -> cancelled.getAsBoolean() && created.waiters.get() <= 1;
            ResolvedStream stream = resolveRemote(video, maxHeight, key, compatible, cancelProcess);
            created.future.complete(stream);
            return stream;
        } catch (RuntimeException e) {
            created.future.completeExceptionally(e);
            throw e;
        } finally {
            inflight.remove(key, created);
        }
    }

    static String cacheKey(String videoId, int maxHeight, boolean compatible) {
        return videoId + "@" + maxHeight + (compatible ? "@compat" : "");
    }

    /** Seletor de formato do yt-dlp: padrão (melhor qualidade) ou compatível (MP4 H.264 único). */
    static String formatSelector(int maxHeight, boolean compatible) {
        if (compatible) {
            return "b[ext=mp4][vcodec^=avc1][height<=" + maxHeight + "]"
                    + "/b[ext=mp4][height<=" + maxHeight + "]"
                    + "/b[height<=" + maxHeight + "]"
                    + "/b";
        }
        return "b[height<=" + maxHeight + "][ext=mp4]/b[height<=" + maxHeight + "]"
                + "/bv*[height<=" + maxHeight + "][ext=mp4]+ba[ext=m4a]/bv*[height<=" + maxHeight + "]+ba/b";
    }

    /**
     * Seletor do endereço alternativo: o MESMO formato (mesma altura e mesma
     * estrutura — arquivo único ou DASH) em outro contêiner/codec. É o que o
     * relay usa se o servidor recusar o endereço principal.
     */
    static String alternateSelector(int maxHeight, boolean compatible) {
        if (compatible) {
            return "b[ext=webm][height<=" + maxHeight + "]"
                    + "/b[ext=mp4][height<=" + maxHeight + "][vcodec!=avc1]"
                    + "/b[height<=" + maxHeight + "][ext=mp4]";
        }
        return "bv*[height<=" + maxHeight + "][ext=webm]+ba[ext=webm]"
                + "/bv*[height<=" + maxHeight + "][ext=mp4]+ba[ext=m4a]";
    }

    /**
     * Resolve o vídeo em segundo plano (por exemplo, quando o operador passa o
     * mouse sobre um resultado) para que o clique seguinte seja quase imediato.
     */
    public void prefetch(Video video) {
        if (video == null || video.isLocalFile() || downloadStore.find(video.id).isPresent()) {
            return;
        }
        int maxHeight = settings.get().maxHeight;
        String key = cacheKey(video.id, maxHeight, false);
        CachedUrls cached = cache.get(key);
        if ((cached != null && cached.valid()) || inflight.containsKey(key)) {
            return;
        }
        Thread.ofVirtual().name("palco-prefetch").start(() -> {
            try {
                resolve(video);
            } catch (RuntimeException ignored) {
                // prefetch é apenas uma otimização; erros aparecem quando o vídeo é tocado
            }
        });
    }

    private ResolvedStream awaitShared(CompletableFuture<ResolvedStream> future) {
        try {
            return future.get(TIMEOUT.toSeconds() + 5, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            throw new StreamResolutionException("O YouTube demorou demais para liberar o vídeo. Tente novamente.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new StreamResolutionException("A preparação do vídeo foi interrompida.");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new StreamResolutionException(cause == null || cause.getMessage() == null
                    ? "Não foi possível preparar o vídeo." : cause.getMessage());
        }
    }

    private ResolvedStream resolveRemote(Video video, int maxHeight, String key, boolean compatible,
                                         BooleanSupplier cancelled) {
        // Prioriza um único arquivo MP4 progressivo (áudio + vídeo): abre muito
        // mais rápido do que baixar vídeo e áudio em conexões separadas.
        String format = formatSelector(maxHeight, compatible);
        String altFormat = alternateSelector(maxHeight, compatible);
        long startedAt = System.nanoTime();

        // O endereço alternativo é pedido em paralelo: não atrasa o principal e
        // só é esperado um instante depois que o principal já respondeu.
        CompletableFuture<List<String>> altFuture = CompletableFuture.supplyAsync(() -> {
            try {
                return runFormat(video, altFormat, cancelled);
            } catch (RuntimeException e) {
                return List.<String>of();
            }
        }, PARALLEL);

        List<String> urls = runFormat(video, format, cancelled);
        if (urls.isEmpty()) {
            altFuture.cancel(true);
            throw new StreamResolutionException("Não foi possível obter um link de vídeo para “" + video.title + "”.");
        }
        String mediaUrl = urls.get(0);
        String audioUrl = urls.size() > 1 ? urls.get(1) : null;
        long totalBytes = contentLength(mediaUrl);

        List<String> mediaAlt = new ArrayList<>();
        List<String> audioAlt = new ArrayList<>();
        List<String> altUrls = List.of();
        try {
            // A espera pelo alternativo é contada do INÍCIO da resolução (ele já
            // roda em paralelo com o principal): o tempo total não passa do
            // principal + o que sobrou da janela.
            long left = ALTERNATE_GRACE_MS - (System.nanoTime() - startedAt) / 1_000_000;
            altUrls = altFuture.get(Math.max(0, left), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            altFuture.cancel(true);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            altFuture.cancel(true);
        } catch (ExecutionException e) {
            // sem alternativos: segue com o principal
        }
        // Só aproveita o alternativo se a estrutura for a mesma (arquivo único
        // nos dois, ou DASH com vídeo + áudio nos dois) — misturar os dois
        // perderia o áudio ou o duplicaria.
        if (altUrls.size() == urls.size() && urls.size() <= 2) {
            if (!altUrls.get(0).equals(mediaUrl)) {
                mediaAlt.add(altUrls.get(0));
            }
            if (urls.size() > 1 && !altUrls.get(1).equals(audioUrl)) {
                audioAlt.add(altUrls.get(1));
            }
        }
        CachedUrls entry = new CachedUrls(mediaUrl, audioUrl, totalBytes, System.currentTimeMillis(),
                List.copyOf(mediaAlt), List.copyOf(audioAlt));
        cache.put(key, entry);
        return entry.toStream(video, key);
    }

    /** Roda {@code yt-dlp -f <format> -g} e devolve as URLs (1 = arquivo único; 2 = vídeo e áudio DASH). */
    private List<String> runFormat(Video video, String format, BooleanSupplier cancelled) {
        List<String> args = new ArrayList<>();
        args.add("-f");
        args.add(format);
        args.add("-g");
        args.add("--no-warnings");
        args.add("--no-playlist");
        args.add("--socket-timeout");
        args.add("10");

        List<String> auth = new ArrayList<>(ytDlp.authOptions());
        ProcessResult result = runResolve(args, auth, video.watchUrl(), cancelled);
        if (result.timedOut()) {
            throw new StreamResolutionException("O YouTube demorou demais para liberar o vídeo. Tente novamente.");
        }
        if (!result.ok()) {
            String raw = result.stderr().isBlank() ? result.stdout() : result.stderr();
            // O YouTube às vezes exige verificação ("confirme que você não é um robô").
            // Nesse caso repetimos uma vez usando os cookies do navegador padrão do computador.
            List<String> auto = auth.isEmpty() ? ytDlp.autoCookieOptions() : List.of();
            if (YtDlp.isBotCheck(raw) && !auto.isEmpty()) {
                result = runResolve(args, auto, video.watchUrl(), cancelled);
                if (result.timedOut()) {
                    throw new StreamResolutionException("O YouTube demorou demais para liberar o vídeo. Tente novamente.");
                }
                if (!result.ok()) {
                    raw = result.stderr().isBlank() ? result.stdout() : result.stderr();
                    throw new StreamResolutionException(YtDlp.friendlyError(raw));
                }
            } else {
                throw new StreamResolutionException(YtDlp.friendlyError(raw));
            }
        }
        return result.stdout().lines()
                .map(String::trim)
                .filter(line -> line.startsWith("http://") || line.startsWith("https://"))
                .toList();
    }

    private ProcessResult runResolve(List<String> baseArgs, List<String> auth, String url, BooleanSupplier cancelled) {
        List<String> args = new ArrayList<>(baseArgs);
        args.addAll(auth);
        args.add(url);
        return ytDlp.run(args, TIMEOUT, cancelled);
    }

    /** Tamanho do arquivo (bytes) que o YouTube informa na própria URL: {@code clen=...}. */
    static long contentLength(String url) {
        if (url == null) {
            return 0;
        }
        int query = url.indexOf('?');
        if (query < 0) {
            return 0;
        }
        for (String part : url.substring(query + 1).split("&")) {
            if (part.startsWith("clen=")) {
                try {
                    return Math.max(0, Long.parseLong(part.substring(5)));
                } catch (NumberFormatException ignored) {
                    return 0;
                }
            }
        }
        return 0;
    }

    @Override
    public void invalidate(String videoId) {
        cache.keySet().removeIf(k -> k.startsWith(videoId + "@"));
    }

    @Override
    public boolean jsRuntimeReady() {
        return ytDlp.jsRuntimeReady();
    }
}
