package br.com.palco.media.source;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.LongSupplier;

/**
 * Saúde de cada plano de acesso ao YouTube e o "plano grudado".
 *
 * <p>Cada plano de acesso ({@code AccessPlan}) tem um apelido ({@link #STANDARD} para o
 * acesso padrão; o {@code slug()} do plano para os outros: {@code cookies},
 * {@code cli-web_safari}…). Para cada um o Palco guarda quantas vezes o link
 * resolvido por aquele plano funcionou e quantas vezes o servidor de vídeo o
 * recusou em sequência. Dois "não" seguidos colocam o plano de castigo por
 * {@link #BLOCK_MS} (ele vai para o fim da fila de tentativas, sem sair dela).</p>
 *
 * <p>O <b>plano grudado</b> é o último plano que deu certo (fora o acesso padrão):
 * nas próximas resoluções ele é o primeiro a ser tentado — é o que evita refazer
 * a escada inteira (cookies → outro cliente) em cada vídeo quando o YouTube
 * passa a exigir um cliente específico naquela rede. Fica gravado em
 * {@code source-health.json} na pasta de dados do app.</p>
 *
 * <p>O arquivo é pequeno e regravado a cada mudança (escrita atômica: grava num
 * temporário e renomeia). Arquivo ausente, corrompido ou com valores absurdos
 * volta ao estado inicial sem derrubar nada.</p>
 */
public final class SourceHealthStore {

    /** Apelido do plano padrão (acesso padrão, sem cookies renovados nem cliente escolhido). */
    public static final String STANDARD = "standard";

    /** Quantas recusas seguidas colocam o plano de castigo. */
    public static final int FAILURES_TO_BLOCK = 2;

    /** Por quanto tempo um plano recusado fica atrás dos outros na ordem de tentativa. */
    public static final long BLOCK_MS = 10 * 60_000L;

    /** Saúde de um plano (imutável). */
    public record Entry(int successes, int consecutiveFailures, long lastSuccessAt, long lastFailureAt,
                        long blockedUntil) {
        public static final Entry EMPTY = new Entry(0, 0, 0, 0, 0);

        public boolean blockedAt(long now) {
            return blockedUntil > now;
        }
    }

    /** Formato do arquivo. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Data(int version, String sticky, Map<String, Entry> entries) {
        public Data {
            entries = entries == null ? Map.of() : entries;
        }
    }

    private final Path file;
    private final ObjectMapper mapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    private final LongSupplier clock;
    private String sticky = "";
    private final Map<String, Entry> entries = new LinkedHashMap<>();

    public SourceHealthStore(Path file) {
        this(file, System::currentTimeMillis);
    }

    public SourceHealthStore(Path file, LongSupplier clock) {
        this.file = file;
        this.clock = clock == null ? System::currentTimeMillis : clock;
        load();
    }

    /** Apelido usado para o plano padrão; os demais usam o próprio {@code slug()}. */
    public static String slugOf(String planSlug) {
        return planSlug == null || planSlug.isBlank() ? STANDARD : planSlug;
    }

    // ------------------------------------------------------------------ leitura

    /** Plano grudado (o último que funcionou fora o padrão); vazio quando não há. */
    public synchronized String sticky() {
        return sticky;
    }

    public synchronized boolean blocked(String slug) {
        return blockedAt(slug, clock.getAsLong());
    }

    public synchronized boolean blockedAt(String slug, long now) {
        Entry e = entries.get(slugOf(slug));
        return e != null && e.blockedAt(now);
    }

    /** Cópia da saúde de todos os planos já vistos (ordem de inserção). */
    public synchronized Map<String, Entry> snapshot() {
        return Collections.unmodifiableMap(new LinkedHashMap<>(entries));
    }

    // ------------------------------------------------------------------ escrita

    /** O link resolvido por este plano funcionou (o vídeo começou a tocar). */
    public synchronized void recordSuccess(String slug) {
        String key = slugOf(slug);
        long now = clock.getAsLong();
        Entry e = entries.getOrDefault(key, Entry.EMPTY);
        entries.put(key, new Entry(e.successes() + 1, 0, now, e.lastFailureAt(), 0));
        save();
    }

    /**
     * O plano falhou. {@code refused} = o servidor de vídeo recusou o link (HTTP
     * 403/410): a recusa manda o plano para o castigo na hora; uma falha
     * qualquer (rede, yt-dlp) só o manda depois de {@link #FAILURES_TO_BLOCK}
     * seguidas.
     */
    public synchronized void recordFailure(String slug, boolean refused) {
        String key = slugOf(slug);
        long now = clock.getAsLong();
        Entry e = entries.getOrDefault(key, Entry.EMPTY);
        int failures = e.consecutiveFailures() + 1;
        long blockedUntil = e.blockedUntil();
        if (refused || failures >= FAILURES_TO_BLOCK) {
            blockedUntil = now + BLOCK_MS;
        }
        entries.put(key, new Entry(e.successes(), failures, e.lastSuccessAt(), now, blockedUntil));
        if (blockedUntil > now && key.equals(sticky)) {
            sticky = ""; // o plano grudado foi recusado: deixa de ser o preferido
        }
        save();
    }

    /** Define o plano grudado (vazio ou nulo limpa). */
    public synchronized void stick(String slug) {
        String next = slug == null ? "" : slug;
        if (Objects.equals(sticky, next)) {
            return;
        }
        sticky = next;
        save();
    }

    /** Esquece tudo (usado nos testes e quando o operador quiser recomeçar do padrão). */
    public synchronized void clear() {
        sticky = "";
        entries.clear();
        save();
    }

    // ------------------------------------------------------------------ arquivo

    private void load() {
        try {
            if (file != null && Files.isRegularFile(file)) {
                Data data = mapper.readValue(file.toFile(), Data.class);
                if (data != null) {
                    sticky = data.sticky() == null ? "" : data.sticky();
                    long now = clock.getAsLong();
                    for (Map.Entry<String, Entry> e : data.entries().entrySet()) {
                        Entry v = e.getValue();
                        if (e.getKey() == null || e.getKey().isBlank() || v == null) {
                            continue;
                        }
                        // castigo vencido há muito tempo não é mais castigo
                        long blockedUntil = v.blockedUntil() > now ? v.blockedUntil() : 0;
                        entries.put(e.getKey(), new Entry(Math.max(0, v.successes()),
                                Math.max(0, v.consecutiveFailures()), Math.max(0, v.lastSuccessAt()),
                                Math.max(0, v.lastFailureAt()), blockedUntil));
                    }
                }
            }
        } catch (IOException | RuntimeException e) {
            sticky = "";
            entries.clear();
            System.err.println("[Palco] Não foi possível ler a saúde dos planos de acesso; recomeçando: "
                    + e.getMessage());
        }
    }

    private void save() {
        if (file == null) {
            return;
        }
        try {
            Files.createDirectories(file.toAbsolutePath().getParent());
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            mapper.writeValue(tmp.toFile(), new Data(1, sticky, new LinkedHashMap<>(entries)));
            try {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicNotSupported) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            System.err.println("[Palco] Falha ao salvar a saúde dos planos de acesso: " + e.getMessage());
        }
    }
}
