package br.com.palco.cache;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import br.com.palco.core.Diag;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * Manifesto do cache local: {@code <dados do usuário>/cache/manifest.json}.
 *
 * <p>É a fonte da verdade do que o Palco tem guardado — quais formatos, quanto
 * de cada faixa, se está completo, quando foi usado e quais vídeos estão
 * fixados (pinos nunca são removidos por falta de espaço). A gravação é
 * atômica (arquivo temporário + troca) e a leitura é tolerante: manifesto
 * ausente, corrompido ou de versão futura vira um manifesto vazio, e o
 * {@link MediaCache} reconstrói o que existir em disco.</p>
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public final class CacheManifest {
    public static final int VERSION = 1;

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT)
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    public int version = VERSION;
    /** Chave do stream ({@code videoId@altura}) → entrada. */
    public Map<String, CacheEntry> entries = new LinkedHashMap<>();
    /** Vídeos fixados pelo operador: nunca saem do cache por falta de espaço. */
    public Set<String> pinned = new LinkedHashSet<>();

    public CacheManifest() {
    }

    public static CacheManifest load(Path file) {
        try {
            if (file == null || !Files.isRegularFile(file)) {
                return new CacheManifest();
            }
            CacheManifest m = MAPPER.readValue(file.toFile(), CacheManifest.class);
            if (m == null) {
                return new CacheManifest();
            }
            if (m.entries == null) {
                m.entries = new LinkedHashMap<>();
            }
            if (m.pinned == null) {
                m.pinned = new LinkedHashSet<>();
            }
            if (m.version > VERSION) {
                Diag.log("cache", "manifesto do cache de versão " + m.version + " (mais novo que o app) — lendo mesmo assim");
            }
            m.version = VERSION;
            return m;
        } catch (Exception e) {
            Diag.log("cache", "manifesto do cache ilegível (" + e.getMessage() + ") — começando um novo");
            return new CacheManifest();
        }
    }

    /** Grava o manifesto de forma atômica (temporário no mesmo diretório + troca). */
    public void save(Path file) {
        try {
            Path parent = file.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            MAPPER.writeValue(tmp.toFile(), this);
            try {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicFailed) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Exception e) {
            Diag.log("cache", "não consegui gravar o manifesto do cache (" + e.getMessage() + ")");
        }
    }
}
