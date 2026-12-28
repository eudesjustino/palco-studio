package br.com.palco.media;

import br.com.palco.domain.Video;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Fila de preparo preditiva: o trabalho que o app adianta <b>antes</b> do
 * clique — resolver o link e guardar a janela de partida no cache local.
 *
 * <p>Não executa nada: só decide a ordem. Cada origem (a busca, a fila, o
 * mouse) informa seus pedidos com uma prioridade; um vídeo pedido por duas
 * origens vale pela mais urgente. O worker chama {@link #peek()}, prepara o
 * item e avisa {@link #done(Item)}; se o item saiu da fila ou apareceu algo
 * mais urgente no meio do caminho, {@link #preempted(Item)} manda parar e o
 * item continua na fila para ser retomado depois.</p>
 *
 * <p>Prioridades (menor número = primeiro):</p>
 * <ol>
 *   <li>{@link #PRIORITY_MOUSE} — cartão sob o mouse;</li>
 *   <li>{@link #PRIORITY_NEXT} — próximo item da fila (o que toca em seguida);</li>
 *   <li>{@link #PRIORITY_VISIBLE} — o que está visível na tela, de cima para baixo;</li>
 *   <li>{@link #PRIORITY_AHEAD} — logo abaixo da dobra (ou os próximos da fila);</li>
 *   <li>{@link #PRIORITY_BACKGROUND} — o resto da fila, em ordem.</li>
 * </ol>
 */
public final class PrepQueue {

    public static final int PRIORITY_MOUSE = 0;
    public static final int PRIORITY_NEXT = 1;
    public static final int PRIORITY_VISIBLE = 2;
    public static final int PRIORITY_AHEAD = 3;
    public static final int PRIORITY_BACKGROUND = 4;

    /** Um pedido de preparo de uma origem (ex.: {@code "busca"}, {@code "fila"}, {@code "mouse"}). */
    public record Demand(String origin, Video video, int priority) {
    }

    /** Um vídeo a preparar, com a prioridade efetiva (a mais urgente entre as origens). */
    public record Item(String videoId, Video video, int priority, long seq) {
    }

    private static final class Entry {
        final Video video;
        final long seq;
        final Map<String, Integer> origins = new LinkedHashMap<>();

        Entry(Video video, long seq) {
            this.video = video;
            this.seq = seq;
        }

        int priority() {
            int p = Integer.MAX_VALUE;
            for (int v : origins.values()) {
                p = Math.min(p, v);
            }
            return p;
        }
    }

    private final Map<String, Entry> entries = new LinkedHashMap<>();
    private long seq;

    /**
     * Substitui todos os pedidos de uma origem. Pedidos que outra origem também
     * fez continuam na fila; os que só esta origem pedia saem.
     */
    public synchronized void replace(String origin, List<Demand> demands) {
        String key = origin == null ? "" : origin;
        entries.values().removeIf(e -> {
            e.origins.remove(key);
            return e.origins.isEmpty();
        });
        if (demands == null) {
            return;
        }
        for (Demand d : demands) {
            if (d == null || d.video() == null || d.video().id == null || d.video().id.isBlank()) {
                continue;
            }
            Entry e = entries.get(d.video().id);
            if (e == null) {
                e = new Entry(d.video(), seq++);
                entries.put(d.video().id, e);
            }
            e.origins.put(key, d.priority());
        }
    }

    /** Tira um vídeo da fila em todas as origens (ex.: saiu da Fila, busca nova). */
    public synchronized void remove(String videoId) {
        if (videoId != null) {
            entries.remove(videoId);
        }
    }

    /** Esvazia a fila. */
    public synchronized void clear() {
        entries.clear();
    }

    /** Próximo item a preparar: maior prioridade; no empate, o pedido mais antigo. */
    public synchronized Item peek() {
        Entry best = null;
        for (Entry e : entries.values()) {
            if (best == null || e.priority() < best.priority()
                    || (e.priority() == best.priority() && e.seq < best.seq)) {
                best = e;
            }
        }
        if (best == null) {
            return null;
        }
        return new Item(best.video.id, best.video, best.priority(), best.seq);
    }

    /** O item terminou (preparado ou desistiu): sai da fila. */
    public synchronized void done(Item item) {
        if (item != null) {
            entries.remove(item.videoId());
        }
    }

    /**
     * O item em andamento deve parar? Sim quando saiu da fila (cartão saiu da
     * tela, vídeo saiu da Fila) ou quando há outro item mais urgente esperando.
     */
    public synchronized boolean preempted(Item item) {
        if (item == null) {
            return true;
        }
        Entry self = entries.get(item.videoId());
        if (self == null) {
            return true;
        }
        for (Entry e : entries.values()) {
            if (e != self && e.priority() < item.priority()) {
                return true;
            }
        }
        return false;
    }

    public synchronized boolean contains(String videoId) {
        return videoId != null && entries.containsKey(videoId);
    }

    public synchronized int priorityOf(String videoId) {
        Entry e = videoId == null ? null : entries.get(videoId);
        return e == null ? Integer.MAX_VALUE : e.priority();
    }

    public synchronized int size() {
        return entries.size();
    }

    public synchronized boolean isEmpty() {
        return entries.isEmpty();
    }

    /** Vídeos na fila, na ordem de prioridade (para log e teste). */
    public synchronized List<String> idsByPriority() {
        List<Entry> list = new ArrayList<>(entries.values());
        list.sort((a, b) -> a.priority() != b.priority()
                ? Integer.compare(a.priority(), b.priority()) : Long.compare(a.seq, b.seq));
        List<String> ids = new ArrayList<>();
        for (Entry e : list) {
            ids.add(e.video.id);
        }
        return ids;
    }
}
