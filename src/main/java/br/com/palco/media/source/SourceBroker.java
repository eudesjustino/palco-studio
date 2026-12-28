package br.com.palco.media.source;

import br.com.palco.core.Diag;
import br.com.palco.core.ProcessRunner;
import br.com.palco.domain.Video;
import br.com.palco.media.AccessPlan;
import br.com.palco.media.ResolvedStream;
import br.com.palco.media.StreamResolutionException;
import br.com.palco.media.StreamResolver;
import br.com.palco.ytdlp.YtDlp;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;

/**
 * Intermediário das fontes do YouTube: decide <b>por qual plano de acesso</b>
 * (acesso padrão, cookies renovados, outro cliente do YouTube…) cada vídeo é
 * resolvido, com base na saúde de cada plano, e resolve em paralelo quando o
 * primeiro demora demais.
 *
 * <ul>
 *   <li><b>Ordem por saúde</b> ({@link #planOrder()}): o plano grudado (último que
 *       funcionou, gravado em {@link SourceHealthStore}) vem primeiro; depois os
 *       demais na ordem canônica; os que o servidor de vídeo recusou há pouco
 *       ficam por último (castigo de {@link SourceHealthStore#BLOCK_MS}), sem
 *       sair da lista.</li>
 *   <li><b>Plano grudado persistido</b>: quando um plano fora o padrão resolve o
 *       vídeo, ele vira o preferido nas próximas resoluções — inclusive depois
 *       de fechar e abrir o app.</li>
 *   <li><b>Hedge</b> ({@link #resolveBest}): o primeiro plano começa na hora; se
 *       não terminar em {@link #hedgeDelayMs}, o próximo plano saudável começa
 *       em paralelo e vale o primeiro que der certo (o outro é cancelado). Uma
 *       falha imediata já libera o próximo, sem esperar o prazo.</li>
 *   <li><b>Pré-resolução</b> ({@link #prefetch}): aquece a resolução em segundo
 *       plano pelo mesmo plano que será tentado primeiro quando o operador
 *       clicar — o clique seguinte vira acerto de cache.</li>
 * </ul>
 *
 * <p>Também registra a saúde: sucesso na resolução conta a favor; a recusa do
 * link pelo servidor de vídeo ({@link #noteRefused}) conta contra. O broker
 * implementa {@link StreamResolver} e repassa tudo o mais ao resolvedor de
 * verdade — quem já o chamava não muda nada.</p>
 */
public final class SourceBroker implements StreamResolver {

    /** Prazo para o primeiro plano responder antes de o próximo entrar em paralelo. */
    public static final long DEFAULT_HEDGE_DELAY_MS = 1_200;

    /** Limite do mapa de "qual plano venceu por vídeo". */
    private static final int MAX_WINS = 64;

    private final StreamResolver delegate;
    private final SourceHealthStore health;
    private final long hedgeDelayMs;
    private final IntSupplier defaultHeight;
    private final ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
    private final Map<String, Integer> wins = new ConcurrentHashMap<>();
    /** Plano que resolveu o link por vídeo (para a recusa marcar o plano certo). */
    private final Map<String, AccessPlan> winPlans = new ConcurrentHashMap<>();

    public SourceBroker(StreamResolver delegate, SourceHealthStore health) {
        this(delegate, health, DEFAULT_HEDGE_DELAY_MS, () -> 1080);
    }

    public SourceBroker(StreamResolver delegate, SourceHealthStore health, long hedgeDelayMs) {
        this(delegate, health, hedgeDelayMs, () -> 1080);
    }

    public SourceBroker(StreamResolver delegate, SourceHealthStore health, long hedgeDelayMs,
                        IntSupplier defaultHeight) {
        this.delegate = delegate;
        this.health = health;
        this.hedgeDelayMs = Math.max(0, hedgeDelayMs);
        this.defaultHeight = defaultHeight == null ? () -> 1080 : defaultHeight;
    }

    // ------------------------------------------------------------------ planos

    /**
     * Os planos alternativos, na ordem canônica (além do acesso padrão):
     * cookies do navegador renovados, depois outro cliente do YouTube.
     */
    public static List<AccessPlan> canonicalPlans() {
        return List.of(
                AccessPlan.cookies(),
                AccessPlan.client("default,-tv_samsung"),
                AccessPlan.client("web_safari"),
                AccessPlan.client("mweb"));
    }

    /** Todos os planos na ordem canônica: o padrão e os alternativos. */
    public static List<AccessPlan> allPlans() {
        List<AccessPlan> all = new ArrayList<>();
        all.add(AccessPlan.STANDARD);
        all.addAll(canonicalPlans());
        return List.copyOf(all);
    }

    public static String slugOf(AccessPlan plan) {
        return plan == null || plan.standard() ? SourceHealthStore.STANDARD : plan.slug();
    }

    /**
     * Ordem de tentativa agora: o plano grudado (se não estiver de castigo)
     * primeiro, depois os saudáveis na ordem canônica, depois os de castigo.
     */
    public List<AccessPlan> planOrder() {
        long now = System.currentTimeMillis();
        List<AccessPlan> healthy = new ArrayList<>();
        List<AccessPlan> blocked = new ArrayList<>();
        for (AccessPlan p : allPlans()) {
            if (health.blockedAt(slugOf(p), now)) {
                blocked.add(p);
            } else {
                healthy.add(p);
            }
        }
        String sticky = health.sticky();
        if (!sticky.isEmpty() && !SourceHealthStore.STANDARD.equals(sticky)) {
            for (int i = 0; i < healthy.size(); i++) {
                if (slugOf(healthy.get(i)).equals(sticky)) {
                    healthy.add(0, healthy.remove(i));
                    break;
                }
            }
        }
        healthy.addAll(blocked);
        return List.copyOf(healthy);
    }

    /**
     * Ordem estável da escada de acesso (a que os índices de acesso usam): o
     * plano grudado primeiro, depois a ordem canônica — o castigo não mexe
     * nesta ordem, para um passo já dado não mudar de plano no meio do caminho.
     */
    public List<AccessPlan> ladder() {
        List<AccessPlan> all = new ArrayList<>(allPlans());
        String sticky = health.sticky();
        if (!sticky.isEmpty() && !SourceHealthStore.STANDARD.equals(sticky)) {
            for (int i = 0; i < all.size(); i++) {
                if (slugOf(all.get(i)).equals(sticky)) {
                    all.add(0, all.remove(i));
                    break;
                }
            }
        }
        return List.copyOf(all);
    }

    /** Plano do passo de acesso informado (0 = o primeiro da escada; acima do total = o último). */
    public AccessPlan planAt(int access) {
        List<AccessPlan> order = ladder();
        return order.get(Math.max(0, Math.min(access, order.size() - 1)));
    }

    /** Quantos passos de acesso existem (sempre todos os planos, inclusive os de castigo). */
    public int steps() {
        return allPlans().size();
    }

    /** Posição do plano na escada (-1 se não estiver na lista). */
    public int indexOf(AccessPlan plan) {
        String slug = slugOf(plan);
        List<AccessPlan> order = ladder();
        for (int i = 0; i < order.size(); i++) {
            if (slugOf(order.get(i)).equals(slug)) {
                return i;
            }
        }
        return -1;
    }

    /** Índice (na escada) do plano que resolveu o vídeo pela última vez; {@code fallback} se não houver. */
    public int lastWinIndex(String videoId, int fallback) {
        Integer i = videoId == null ? null : wins.get(videoId);
        return i == null ? fallback : i;
    }

    /** O servidor de vídeo recusou o link deste plano (HTTP 403/410): conta contra a saúde dele. */
    public void noteRefused(AccessPlan plan) {
        String slug = slugOf(plan);
        health.recordFailure(slug, true);
        Diag.log("source", "Plano de acesso " + labelOf(plan) + " recusado pelo servidor de vídeo; "
                + "ficará atrás dos outros por " + (SourceHealthStore.BLOCK_MS / 60_000) + " min");
    }

    /**
     * O link deste plano tocou de verdade (o vídeo começou na tela, não só o
     * link foi resolvido): se não é o padrão, vira o plano grudado — o primeiro
     * a ser tentado nas próximas resoluções, inclusive depois de reabrir o app.
     * O sucesso da resolução já foi contado quando o link veio.
     */
    public void noteWorked(AccessPlan plan) {
        String slug = slugOf(plan);
        if (!SourceHealthStore.STANDARD.equals(slug) && !slug.equals(health.sticky())) {
            health.stick(slug);
            Diag.log("source", "Plano de acesso " + labelOf(plan) + " tocou: passa a ser o plano preferido");
        }
    }

    public SourceHealthStore health() {
        return health;
    }

    /** Texto curto do plano para o log e para a Administração (o mesmo que o AccessPlan usa nas mensagens). */
    public static String labelOf(AccessPlan plan) {
        return plan == null ? "o acesso padrão" : plan.label();
    }

    // ------------------------------------------------------------------ hedge

    /** Uma tentativa de resolução em andamento. */
    private static final class Attempt {
        final AccessPlan plan;
        volatile ResolvedStream stream;
        volatile RuntimeException error;

        Attempt(AccessPlan plan) {
            this.plan = plan;
        }
    }

    /**
     * Resolve o vídeo pelo melhor plano disponível, com hedge: o primeiro plano
     * da ordem começa na hora; se demorar mais que o prazo (ou falhar), o
     * próximo plano saudável entra em paralelo e vale o primeiro que conseguir.
     */
    public ResolvedStream resolveBest(Video video, int maxHeight, boolean compatible, BooleanSupplier cancelled) {
        BooleanSupplier cancel = cancelled == null ? () -> false : cancelled;
        if (cancel.getAsBoolean()) {
            throw new ProcessRunner.CancelledException();
        }
        List<AccessPlan> order = planOrder();
        if (hedgeDelayMs <= 0) {
            return attemptOnly(video, maxHeight, compatible, order.get(0), cancel);
        }
        BlockingQueue<Attempt> finished = new LinkedBlockingQueue<>();
        List<Attempt> running = new ArrayList<>();
        AtomicBoolean won = new AtomicBoolean(false);
        int next = 0;
        long hedgeAt = 0;
        RuntimeException lastError = null;
        long startedAt = System.nanoTime();
        try {
            while (true) {
                if (cancel.getAsBoolean()) {
                    won.set(true);
                    cancelRunning(running);
                    throw new ProcessRunner.CancelledException();
                }
                long now = System.nanoTime();
                if (next < order.size() && (running.isEmpty() || now - hedgeAt >= 0)) {
                    AccessPlan plan = order.get(next++);
                    Attempt a = new Attempt(plan);
                    running.add(a);
                    pool.submit(() -> runAttempt(a, video, maxHeight, compatible, cancel, won, finished));
                    hedgeAt = System.nanoTime() + hedgeDelayMs * 1_000_000L;
                }
                if (running.isEmpty()) {
                    break; // todos os planos falharam
                }
                long waitMs = next < order.size()
                        ? Math.max(0, (hedgeAt - System.nanoTime()) / 1_000_000L)
                        : 200; // todos os planos já estão na rua: só espera terminar
                Attempt done = finished.poll(waitMs, TimeUnit.MILLISECONDS);
                if (done == null) {
                    continue;
                }
                running.remove(done);
                if (done.stream != null) {
                    won.set(true);
                    cancelRunning(running);
                    long ms = (System.nanoTime() - startedAt) / 1_000_000L;
                    String slug = slugOf(done.plan);
                    health.recordSuccess(slug);
                    if (!SourceHealthStore.STANDARD.equals(slug)) {
                        health.stick(slug);
                    }
                    // o índice é o da escada já com o plano grudado: é o passo que o show/prévia assume
                    int idx = indexOf(done.plan);
                    rememberWin(video, done.plan, idx);
                    boolean first = order.get(0).equals(done.plan);
                    Diag.log("source", "Vídeo " + video.id + ": link resolvido pelo plano " + labelOf(done.plan)
                            + " em " + ms + " ms" + (first ? "" : " (em paralelo: " + labelOf(order.get(0))
                            + " não respondeu primeiro)"));
                    return done.stream;
                }
                lastError = done.error;
                if (done.error instanceof ProcessRunner.CancelledException && cancel.getAsBoolean()) {
                    // o operador pediu outro vídeo: cancelar não é falha do plano
                    won.set(true);
                    cancelRunning(running);
                    throw done.error;
                }
                boolean refused = isRefused(messageOf(done.error));
                health.recordFailure(slugOf(done.plan), refused);
                Diag.log("source", "Vídeo " + video.id + ": plano " + labelOf(done.plan) + " falhou ("
                        + messageOf(done.error) + ")" + (next < order.size() ? "; indo para o próximo" : ""));
                if (running.isEmpty()) {
                    hedgeAt = 0; // libera o próximo imediatamente
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            won.set(true);
            cancelRunning(running);
            throw new StreamResolutionException("A preparação do vídeo foi interrompida.");
        }
        won.set(true);
        throw lastError != null ? lastError
                : new StreamResolutionException("Não foi possível preparar o vídeo.");
    }

    private ResolvedStream attemptOnly(Video video, int maxHeight, boolean compatible, AccessPlan plan,
                                       BooleanSupplier cancel) {
        long startedAt = System.nanoTime();
        try {
            ResolvedStream s = callDelegate(video, maxHeight, compatible, cancel, plan);
            int idx = indexOf(plan);
            rememberWin(video, plan, idx);
            health.recordSuccess(slugOf(plan));
            // sem grudar: quem gruda é a reprodução (noteWorked). Um plano da escada
            // pode resolver o link e ainda ser recusado pelo servidor de vídeo.
            Diag.log("source", "Vídeo " + video.id + ": link resolvido pelo plano " + labelOf(plan) + " em "
                    + (System.nanoTime() - startedAt) / 1_000_000L + " ms" + (idx > 0 ? " (passo " + idx + " da escada de acesso)" : ""));
            return s;
        } catch (RuntimeException e) {
            if (e instanceof ProcessRunner.CancelledException) {
                throw e; // cancelado não é falha do plano
            }
            health.recordFailure(slugOf(plan), isRefused(messageOf(e)));
            throw e;
        }
    }

    private void runAttempt(Attempt a, Video video, int maxHeight, boolean compatible, BooleanSupplier cancel,
                            AtomicBoolean won, BlockingQueue<Attempt> finished) {
        try {
            BooleanSupplier c = () -> cancel.getAsBoolean() || won.get();
            a.stream = callDelegate(video, maxHeight, compatible, c, a.plan);
        } catch (RuntimeException e) {
            a.error = e;
        } finally {
            finished.add(a);
        }
    }

    private ResolvedStream callDelegate(Video video, int maxHeight, boolean compatible, BooleanSupplier cancel,
                                        AccessPlan plan) {
        if (compatible) {
            return delegate.resolveCompatible(video, cancel, plan);
        }
        int h = maxHeight > 0 ? maxHeight : defaultHeight.getAsInt();
        return delegate.resolveQuality(video, Math.max(144, h), cancel, plan);
    }

    private static void cancelRunning(List<Attempt> running) {
        running.clear(); // as tentativas perdedoras veem "won" e param no próximo passo do yt-dlp
    }

    private void rememberWin(Video video, AccessPlan plan, int index) {
        if (video == null || video.id == null) {
            return;
        }
        if (wins.size() > MAX_WINS) {
            wins.clear();
            winPlans.clear();
        }
        wins.put(video.id, Math.max(0, index));
        if (plan != null) {
            winPlans.put(video.id, plan);
        }
    }

    /** Plano que resolveu o link deste vídeo pela última vez ({@code null} se não houver registro). */
    public AccessPlan lastWonPlan(String videoId) {
        return videoId == null ? null : winPlans.get(videoId);
    }

    /** O texto indica que o servidor de vídeo recusou o link (HTTP 403/410) ou que o YouTube pediu verificação? */
    public static boolean isRefused(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        String t = text.toLowerCase(Locale.ROOT);
        return t.contains("http 403") || t.contains("http 410") || t.contains("recusou o link")
                || t.contains("forbidden") || t.contains("verificação anti-bot") || YtDlp.isBotCheck(text);
    }

    private static String messageOf(Throwable e) {
        if (e == null) {
            return "erro desconhecido";
        }
        return e.getMessage() == null || e.getMessage().isBlank() ? e.getClass().getSimpleName() : e.getMessage();
    }

    // ------------------------------------------------------------------ StreamResolver

    @Override
    public ResolvedStream resolve(Video video) {
        return resolveBest(video, defaultHeight.getAsInt(), false, () -> false);
    }

    @Override
    public ResolvedStream resolve(Video video, BooleanSupplier cancelled) {
        return resolveBest(video, defaultHeight.getAsInt(), false, cancelled);
    }

    @Override
    public ResolvedStream resolveCompatible(Video video) {
        return resolveBest(video, defaultHeight.getAsInt(), true, () -> false);
    }

    @Override
    public ResolvedStream resolveCompatible(Video video, BooleanSupplier cancelled) {
        return resolveBest(video, defaultHeight.getAsInt(), true, cancelled);
    }

    @Override
    public ResolvedStream resolveCompatible(Video video, BooleanSupplier cancelled, AccessPlan plan) {
        return single(video, 0, true, cancelled, plan);
    }

    @Override
    public ResolvedStream resolveQuality(Video video, int maxHeight, BooleanSupplier cancelled) {
        return resolveBest(video, maxHeight, false, cancelled);
    }

    @Override
    public ResolvedStream resolveQuality(Video video, int maxHeight, BooleanSupplier cancelled, AccessPlan plan) {
        return single(video, maxHeight, false, cancelled, plan);
    }

    /** Uma tentativa só, com o plano pedido (usado pela escada de recusa e pelas retomadas). */
    private ResolvedStream single(Video video, int maxHeight, boolean compatible, BooleanSupplier cancelled,
                                  AccessPlan plan) {
        AccessPlan p = plan == null ? AccessPlan.STANDARD : plan;
        return attemptOnly(video, maxHeight, compatible, p, cancelled == null ? () -> false : cancelled);
    }

    /**
     * Pré-resolução: aquece o link do vídeo em segundo plano pelo plano que será
     * tentado primeiro (grudado/saudável) — o clique seguinte acerta o cache.
     */
    @Override
    public void prefetch(Video video) {
        if (video == null || video.isLocalFile()) {
            return;
        }
        try {
            pool.submit(() -> {
                try {
                    resolveBest(video, defaultHeight.getAsInt(), false, () -> false);
                } catch (RuntimeException ignored) {
                    // pré-resolução é só uma otimização; o erro aparece quando o vídeo for pedido
                }
            });
        } catch (RuntimeException ignored) {
            // app fechando
        }
    }

    @Override
    public void invalidate(String videoId) {
        delegate.invalidate(videoId);
    }

    @Override
    public boolean jsRuntimeReady() {
        return delegate.jsRuntimeReady();
    }
}
