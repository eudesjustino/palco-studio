package br.com.palco.media;

import br.com.palco.core.AppSettings;
import br.com.palco.core.Diag;
import br.com.palco.core.ProcessRunner;
import br.com.palco.core.ProcessResult;
import br.com.palco.domain.DownloadRecord;
import br.com.palco.domain.Video;
import br.com.palco.download.DownloadStore;
import br.com.palco.ytdlp.YtDlp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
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
 *
 * <p>Junto com cada endereço, o resolvedor lê o {@code http_headers} do formato
 * que o yt-dlp escolheu ({@code --print}) e os guarda no {@link ResolvedStream}:
 * o relay e a pré-carga repetem esses cabeçalhos (o User-Agent do cliente do
 * YouTube, por exemplo) ao pedir os bytes, em vez de mandar sempre um Chrome de
 * computador. O googlevideo confere o User-Agent com o cliente que pediu o link
 * e responde 403 quando não bate.</p>
 *
 * <p>Um {@link AccessPlan} permite repetir a resolução renovando os cookies do
 * navegador (arquivo automático do Palco) ou pedindo outro cliente do YouTube
 * ({@code --extractor-args youtube:player_client=…}), quando o servidor recusa
 * o link.</p>
 */
public final class YtDlpStreamResolver implements StreamResolver {
    private static final long CACHE_TTL_MS = Duration.ofMinutes(8).toMillis();
    private static final Duration TIMEOUT = Duration.ofSeconds(45);
    /** Quanto esperar pelo formato alternativo (roda em paralelo; não atrasa o início). */
    private static final long ALTERNATE_GRACE_MS = 900;
    /** Executor das chamadas em paralelo (threads virtuais). */
    private static final ExecutorService PARALLEL = Executors.newVirtualThreadPerTaskExecutor();

    /** Marcas das linhas de saída do yt-dlp ({@code --print}). */
    static final String URL_TAG = "PALCOURL";
    static final String HDR_TAG = "PALCOHDR";
    static final String FMTS_TAG = "PALCOFMTS";

    /**
     * Caminho rápido da resolução: pede ao yt-dlp para não baixar a página do
     * vídeo nem as configurações do player — só a resposta da API do player,
     * que já traz as URLs. Medido com o yt-dlp real (2026.12.12) para o mesmo
     * formato (137+140, 1080p): ~1,8 s contra ~3,2–3,9 s do caminho completo.
     * Se esse caminho falhar, o resolvedor repete do jeito completo.
     */
    static final String FAST_PLAYER_SKIP = "youtube:player_skip=webpage,configs";

    private static final ObjectMapper JSON = new ObjectMapper();
    /** Cabeçalhos que não são repetidos (o relay manda os seus: Range, Accept-Encoding; o resto é proibido pelo HttpClient). */
    private static final Set<String> SKIP_HEADERS = Set.of("host", "content-length", "connection", "upgrade",
            "expect", "range", "accept-encoding");

    /** O que uma chamada ao yt-dlp devolveu: URLs e os cabeçalhos HTTP de cada faixa. */
    record FormatResult(List<String> urls, Map<String, String> videoHeaders, Map<String, String> audioHeaders) {
        static final FormatResult EMPTY = new FormatResult(List.of(), Map.of(), Map.of());
    }

    private record CachedUrls(String mediaUrl, String audioUrl, long totalBytes, long resolvedAt,
                              List<String> mediaAlternates, List<String> audioAlternates,
                              Map<String, String> mediaHeaders, Map<String, String> audioHeaders) {
        boolean valid() {
            return System.currentTimeMillis() - resolvedAt < CACHE_TTL_MS;
        }

        ResolvedStream toStream(Video video, String cacheKey) {
            return new ResolvedStream(mediaUrl, audioUrl, null, video.title, totalBytes, cacheKey,
                    mediaAlternates, audioAlternates, mediaHeaders, audioHeaders);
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
        return resolveInternal(video, false, () -> false, 0, AccessPlan.STANDARD);
    }

    @Override
    public ResolvedStream resolve(Video video, BooleanSupplier cancelled) {
        return resolveInternal(video, false, cancelled, 0, AccessPlan.STANDARD);
    }

    /**
     * Perfil "compatível": pede ao yt-dlp um único arquivo MP4 progressivo com
     * H.264 + AAC (até 720p, o máximo que o YouTube oferece assim). É o formato
     * que o VLC 3 abre com mais facilidade — sem DASH em dois streams e sem
     * codecs novos (VP9/AV1) —, usado quando o VLC recusa o stream padrão.
     */
    @Override
    public ResolvedStream resolveCompatible(Video video) {
        return resolveInternal(video, true, () -> false, 0, AccessPlan.STANDARD);
    }

    @Override
    public ResolvedStream resolveCompatible(Video video, BooleanSupplier cancelled) {
        return resolveInternal(video, true, cancelled, 0, AccessPlan.STANDARD);
    }

    @Override
    public ResolvedStream resolveCompatible(Video video, BooleanSupplier cancelled, AccessPlan plan) {
        return resolveInternal(video, true, cancelled, 0, plan);
    }

    /** Qualidade limitada a {@code maxHeight} pixels (qualidade adaptativa do show/prévia). */
    @Override
    public ResolvedStream resolveQuality(Video video, int maxHeight, BooleanSupplier cancelled) {
        return resolveInternal(video, false, cancelled, Math.max(144, maxHeight), AccessPlan.STANDARD);
    }

    @Override
    public ResolvedStream resolveQuality(Video video, int maxHeight, BooleanSupplier cancelled, AccessPlan plan) {
        return resolveInternal(video, false, cancelled, Math.max(144, maxHeight), plan);
    }

    private ResolvedStream resolveInternal(Video video, boolean compatible, BooleanSupplier cancelled, int maxHeightOverride,
                                           AccessPlan plan) {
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

        AccessPlan p = plan == null ? AccessPlan.STANDARD : plan;
        int maxHeight = maxHeightOverride > 0 ? maxHeightOverride : settings.get().maxHeight;
        String key = cacheKey(video.id, maxHeight, compatible) + (p.standard() ? "" : "@" + p.slug());
        // O cache vale para qualquer plano: a chave já inclui o plano (slug) e
        // invalidate(videoId) apaga todas as variantes do vídeo. Sem isto o plano
        // grudado (outro cliente do YouTube) chamaria o yt-dlp de novo a cada
        // vídeo, mesmo com o link recém-resolvido.
        CachedUrls cached = cache.get(key);
        if (cached != null && cached.valid()) {
            return cached.toStream(video, key);
        }
        // O preparo resolveu o vídeo numa altura e o clique no show pediu outra
        // (a altura inicial depende da velocidade medida): a URL resolve o mesmo
        // vídeo em qualquer altura, então reaproveita a entrada válida do mesmo
        // perfil e plano — e com ela a mesma chave do cache local, onde a janela
        // de partida do preparo já está guardada. Sem isto o clique rodaria o
        // yt-dlp de novo (segundos) e os primeiros bytes viriam da rede.
        String suffix = (compatible ? "@compat" : "") + (p.standard() ? "" : "@" + p.slug());
        String otherKey = bestOtherHeight(cache.keySet(), video.id, maxHeight, suffix);
        if (otherKey != null) {
            CachedUrls other = cache.get(otherKey);
            if (other != null && other.valid()) {
                Diag.log("ytdlp", "Vídeo " + video.id + ": reaproveitando a resolução já feita ("
                        + otherKey + ") para o pedido " + key);
                return other.toStream(video, otherKey);
            }
        }

        Pending created = new Pending();
        Pending existing = inflight.putIfAbsent(key, created);
        if (existing != null) {
            existing.waiters.incrementAndGet();
            return awaitShared(existing.future);
        }
        try {
            if (p.refreshCookies()) {
                // Plano de recusa: reexporta os cookies do navegador antes de pedir o link.
                Diag.log("ytdlp", "Vídeo " + video.id + ": renovando os cookies do navegador antes de resolver de novo");
                ytDlp.refreshCookies();
            }
            // Só cancela o processo do yt-dlp se este pedido foi descartado e
            // ninguém mais está esperando pela mesma resolução.
            BooleanSupplier cancelProcess = () -> cancelled.getAsBoolean() && created.waiters.get() <= 1;
            ResolvedStream stream = resolveRemote(video, maxHeight, key, compatible, cancelProcess, p);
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

    /**
     * Chave de cache de outra altura já resolvida para o mesmo vídeo, mesmo
     * perfil (normal/compatível) e mesmo plano ({@code suffix}). Prefere a menor
     * altura que ainda atende ao pedido ({@code >= maxHeight}); se nenhuma
     * atende, a maior disponível. {@code null} quando não há outra altura.
     */
    static String bestOtherHeight(Set<String> keys, String videoId, int maxHeight, String suffix) {
        String prefix = videoId + "@";
        String best = null;
        int bestHeight = -1;
        for (String k : keys) {
            if (k == null || !k.startsWith(prefix) || !k.endsWith(suffix)
                    || k.length() <= prefix.length() + suffix.length()) {
                continue;
            }
            int h;
            try {
                h = Integer.parseInt(k.substring(prefix.length(), k.length() - suffix.length()));
            } catch (NumberFormatException e) {
                continue;
            }
            if (best == null) {
                best = k;
                bestHeight = h;
                continue;
            }
            boolean hCovers = h >= maxHeight;
            boolean bCovers = bestHeight >= maxHeight;
            if (hCovers != bCovers) {
                if (hCovers) {
                    best = k;
                    bestHeight = h;
                }
            } else if (hCovers && h < bestHeight) {
                best = k;
                bestHeight = h;
            } else if (!hCovers && h > bestHeight) {
                best = k;
                bestHeight = h;
            }
        }
        return best;
    }

    /** Seletor de formato do yt-dlp: padrão (melhor qualidade) ou compatível (MP4 H.264 único). */
    static String formatSelector(int maxHeight, boolean compatible) {
        if (compatible) {
            return "b[ext=mp4][vcodec^=avc1][height<=" + maxHeight + "]"
                    + "/b[ext=mp4][height<=" + maxHeight + "]"
                    + "/b[height<=" + maxHeight + "]"
                    + "/b";
        }
        // Padrão: a MAIOR qualidade em DASH (vídeo e áudio em faixas separadas,
        // baixadas pelo relay local) até o máximo da Administração. O arquivo
        // único progressivo do YouTube vai só até 720p e muitas vezes só existe
        // em 360p (formato 18): por isso fica como ÚLTIMO recurso, só para o
        // vídeo que não tem faixas separadas. Até 1080p o H.264 em MP4 vem
        // primeiro (é o que o VLC abre com mais facilidade e tem a maior taxa);
        // acima disso o YouTube só oferece VP9/AV1, e vale o melhor disponível.
        String h264 = maxHeight <= 1080
                ? "bv*[height<=" + maxHeight + "][ext=mp4][vcodec^=avc1]+ba[ext=m4a]/" : "";
        return h264
                + "bv*[height<=" + maxHeight + "][ext=mp4]+ba[ext=m4a]"
                + "/bv*[height<=" + maxHeight + "]+ba"
                + "/b[height<=" + maxHeight + "][ext=mp4]/b[height<=" + maxHeight + "]/b";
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
     * Argumentos do yt-dlp para obter as URLs e os cabeçalhos HTTP do formato
     * escolhido: {@code --print} de cada formato selecionado (a URL e o
     * {@code http_headers} em JSON; no DASH, {@code requested_formats} traz as
     * duas faixas na ordem vídeo, áudio). {@code --print} já implica simular
     * (não baixa nada).
     */
    static List<String> formatArgs(String format, AccessPlan plan) {
        List<String> args = new ArrayList<>();
        args.add("-f");
        args.add(format);
        args.add("--print");
        args.add(URL_TAG + " %(url)s");
        args.add("--print");
        args.add(HDR_TAG + " %(http_headers)j");
        args.add("--print");
        args.add(FMTS_TAG + " %(requested_formats)j");
        args.add("--no-warnings");
        args.add("--no-playlist");
        args.add("--socket-timeout");
        args.add("10");
        if (plan != null && plan.customClient()) {
            args.add("--extractor-args");
            args.add("youtube:player_client=" + plan.playerClient());
        }
        return args;
    }

    /**
     * Lê a saída do yt-dlp: as linhas marcadas ({@link #URL_TAG}, {@link #HDR_TAG},
     * {@link #FMTS_TAG}) dão as URLs e os cabeçalhos; se não houver marcação
     * (saída antiga, só com URLs), usa as linhas {@code http(s)} como antes.
     */
    static FormatResult parseFormatOutput(String stdout) {
        if (stdout == null || stdout.isBlank()) {
            return FormatResult.EMPTY;
        }
        List<String> urls = new ArrayList<>();
        Map<String, String> videoHeaders = Map.of();
        Map<String, String> audioHeaders = Map.of();
        for (String raw : stdout.lines().toList()) {
            String line = raw == null ? "" : raw.trim();
            if (line.startsWith(URL_TAG + " ")) {
                String value = line.substring(URL_TAG.length() + 1).trim();
                if (isHttp(value) && urls.isEmpty()) {
                    urls.add(value);
                }
            } else if (line.startsWith(HDR_TAG + " ")) {
                Map<String, String> h = parseHeaders(line.substring(HDR_TAG.length() + 1).trim());
                if (!h.isEmpty() && videoHeaders.isEmpty()) {
                    videoHeaders = h;
                }
            } else if (line.startsWith(FMTS_TAG + " ")) {
                List<String> fu = new ArrayList<>();
                List<Map<String, String>> fh = new ArrayList<>();
                parseFormats(line.substring(FMTS_TAG.length() + 1).trim(), fu, fh);
                if (!fu.isEmpty()) {
                    urls = fu;
                    if (!fh.isEmpty() && !fh.get(0).isEmpty()) {
                        videoHeaders = fh.get(0);
                    }
                    if (fh.size() > 1 && !fh.get(1).isEmpty()) {
                        audioHeaders = fh.get(1);
                    }
                }
            }
        }
        if (urls.isEmpty()) {
            for (String raw : stdout.lines().toList()) {
                String line = raw == null ? "" : raw.trim();
                if (isHttp(line)) {
                    urls.add(line);
                }
            }
        }
        return new FormatResult(List.copyOf(urls), videoHeaders, audioHeaders);
    }

    private static boolean isHttp(String s) {
        return s != null && (s.startsWith("http://") || s.startsWith("https://"));
    }

    /** {@code requested_formats} em JSON: a URL e os cabeçalhos de cada faixa (vídeo, áudio). */
    private static void parseFormats(String json, List<String> urls, List<Map<String, String>> headers) {
        if (json == null || json.isBlank() || "NA".equalsIgnoreCase(json) || "None".equalsIgnoreCase(json)) {
            return;
        }
        try {
            JsonNode root = JSON.readTree(json);
            if (root == null || !root.isArray()) {
                return;
            }
            for (JsonNode node : root) {
                if (urls.size() >= 2) {
                    break;
                }
                String url = node.path("url").asText("");
                if (!isHttp(url)) {
                    continue;
                }
                urls.add(url);
                headers.add(headersOf(node.path("http_headers")));
            }
        } catch (Exception ignored) {
            // JSON inesperado: segue sem cabeçalhos (o relay usa os padrão)
        }
    }

    /** {@code http_headers} em JSON (objeto nome → valor). */
    static Map<String, String> parseHeaders(String json) {
        if (json == null || json.isBlank() || "NA".equalsIgnoreCase(json) || "None".equalsIgnoreCase(json)) {
            return Map.of();
        }
        try {
            return headersOf(JSON.readTree(json));
        } catch (Exception e) {
            return Map.of();
        }
    }

    private static Map<String, String> headersOf(JsonNode node) {
        if (node == null || !node.isObject()) {
            return Map.of();
        }
        Map<String, String> out = new LinkedHashMap<>();
        node.fields().forEachRemaining(e -> {
            String name = e.getKey() == null ? "" : e.getKey().trim();
            String value = e.getValue() == null || e.getValue().isNull() ? "" : e.getValue().asText("");
            if (name.isEmpty() || value.isEmpty() || SKIP_HEADERS.contains(name.toLowerCase(Locale.ROOT))) {
                return;
            }
            out.put(name, value);
        });
        return out.isEmpty() ? Map.of() : Collections.unmodifiableMap(out);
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
                                         BooleanSupplier cancelled, AccessPlan plan) {
        // Perfil padrão: DASH na maior qualidade (o arquivo único progressivo,
        // que no YouTube para em 720p/360p, só entra se não houver faixas
        // separadas). O relay espera só os primeiros bytes de cada faixa: o
        // vídeo começa a tocar sem esperar o download.
        String format = formatSelector(maxHeight, compatible);
        String altFormat = alternateSelector(maxHeight, compatible);
        long startedAt = System.nanoTime();

        // O endereço alternativo é pedido em paralelo: não atrasa o principal e
        // só é esperado um instante depois que o principal já respondeu.
        CompletableFuture<FormatResult> altFuture = CompletableFuture.supplyAsync(() -> {
            try {
                return runFormat(video, altFormat, cancelled, plan);
            } catch (RuntimeException e) {
                return FormatResult.EMPTY;
            }
        }, PARALLEL);

        FormatResult main = runFormat(video, format, cancelled, plan);
        List<String> urls = main.urls();
        if (urls.isEmpty()) {
            altFuture.cancel(true);
            throw new StreamResolutionException("Não foi possível obter um link de vídeo para “" + video.title + "”.");
        }
        String mediaUrl = urls.get(0);
        String audioUrl = urls.size() > 1 ? urls.get(1) : null;
        long totalBytes = contentLength(mediaUrl);

        List<String> mediaAlt = new ArrayList<>();
        List<String> audioAlt = new ArrayList<>();
        FormatResult alt = FormatResult.EMPTY;
        try {
            // A espera pelo alternativo é contada do INÍCIO da resolução (ele já
            // roda em paralelo com o principal): o tempo total não passa do
            // principal + o que sobrou da janela.
            long left = ALTERNATE_GRACE_MS - (System.nanoTime() - startedAt) / 1_000_000;
            alt = altFuture.get(Math.max(0, left), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            altFuture.cancel(true);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            altFuture.cancel(true);
        } catch (ExecutionException e) {
            // sem alternativos: segue com o principal
        }
        List<String> altUrls = alt.urls();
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
        Diag.log("ytdlp", "Vídeo " + video.id + ": link resolvido com o User-Agent do cliente "
                + shortUserAgent(main.videoHeaders()) + (plan.standard() ? "" : " — " + plan.label()));
        CachedUrls entry = new CachedUrls(mediaUrl, audioUrl, totalBytes, System.currentTimeMillis(),
                List.copyOf(mediaAlt), List.copyOf(audioAlt), main.videoHeaders(), main.audioHeaders());
        cache.put(key, entry);
        return entry.toStream(video, key);
    }

    /** User-Agent (curto) para o log, ou "padrão" quando o yt-dlp não informou. */
    static String shortUserAgent(Map<String, String> headers) {
        if (headers == null || headers.isEmpty()) {
            return "padrão (Chrome de computador)";
        }
        for (Map.Entry<String, String> e : headers.entrySet()) {
            if ("user-agent".equalsIgnoreCase(e.getKey())) {
                String ua = e.getValue() == null ? "" : e.getValue().trim();
                return ua.length() > 90 ? ua.substring(0, 90) + "…" : ua;
            }
        }
        return "padrão (Chrome de computador)";
    }

    /**
     * Roda o yt-dlp com o seletor de formato e devolve as URLs e os cabeçalhos
     * de cada faixa (1 = arquivo único; 2 = vídeo e áudio DASH).
     */
    private FormatResult runFormat(Video video, String format, BooleanSupplier cancelled, AccessPlan plan) {
        List<String> args = formatArgs(format, plan);
        // Caminho rápido: só quando o plano não pede um cliente específico do
        // YouTube (o cliente pedido pelo plano de acesso já vem com os seus
        // próprios argumentos). Falhou? Repete do jeito completo, como sempre.
        if (plan == null || !plan.customClient()) {
            List<String> fast = new ArrayList<>(args);
            fast.add("--extractor-args");
            fast.add(FAST_PLAYER_SKIP);
            Attempt attempt = attemptFormat(video, fast, cancelled);
            if (attempt.formats() != null) {
                return attempt.formats();
            }
            if (attempt.timedOut()) {
                throw new StreamResolutionException(TIMEOUT_MESSAGE);
            }
            if (attempt.botCheck()) {
                // Recusa do YouTube: o caminho completo daria a mesma resposta.
                throw new StreamResolutionException(attempt.error());
            }
            Diag.log("ytdlp", "Vídeo " + video.id + ": o caminho rápido (sem a página do vídeo) não devolveu formatos"
                    + (attempt.error() == null ? "" : " (" + attempt.error() + ")") + "; repetindo a resolução completa");
        }
        Attempt full = attemptFormat(video, args, cancelled);
        if (full.timedOut()) {
            throw new StreamResolutionException(TIMEOUT_MESSAGE);
        }
        if (full.formats() == null) {
            throw new StreamResolutionException(full.error() == null
                    ? "Não foi possível obter um link de vídeo para “" + video.title + "”." : full.error());
        }
        return full.formats();
    }

    private static final String TIMEOUT_MESSAGE = "O YouTube demorou demais para liberar o vídeo. Tente novamente.";

    /** Resultado de uma tentativa de resolução: os formatos, ou o motivo da falha. */
    private record Attempt(FormatResult formats, String error, boolean timedOut, boolean botCheck) {
        static final Attempt TIMEOUT = new Attempt(null, null, true, false);
        static final Attempt EMPTY = new Attempt(null, null, false, false);
    }

    /**
     * Uma chamada ao yt-dlp com os argumentos dados. Se o YouTube pedir
     * verificação anti-bot ("confirme que você não é um robô"), reexporta os
     * cookies do navegador (arquivo automático) e repete uma vez.
     */
    private Attempt attemptFormat(Video video, List<String> args, BooleanSupplier cancelled) {
        List<String> auth = new ArrayList<>(ytDlp.authOptions());
        ProcessResult result = runResolve(args, auth, video.watchUrl(), cancelled);
        if (result.timedOut()) {
            return Attempt.TIMEOUT;
        }
        if (!result.ok()) {
            String raw = result.stderr().isBlank() ? result.stdout() : result.stderr();
            boolean bot = YtDlp.isBotCheck(raw);
            if (bot) {
                List<String> refreshed = ytDlp.refreshCookieOptions();
                if (!refreshed.isEmpty() && !refreshed.equals(auth)) {
                    result = runResolve(args, refreshed, video.watchUrl(), cancelled);
                    if (result.timedOut()) {
                        return Attempt.TIMEOUT;
                    }
                    if (!result.ok()) {
                        raw = result.stderr().isBlank() ? result.stdout() : result.stderr();
                        return new Attempt(null, YtDlp.friendlyError(raw), false, bot);
                    }
                } else {
                    return new Attempt(null, YtDlp.friendlyError(raw), false, bot);
                }
            } else {
                return new Attempt(null, YtDlp.friendlyError(raw), false, false);
            }
        }
        FormatResult formats = parseFormatOutput(result.stdout());
        return formats.urls().isEmpty() ? Attempt.EMPTY : new Attempt(formats, null, false, false);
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
