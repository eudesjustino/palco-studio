package br.com.palco.media.relay;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * O BufferStore é o cache de reprodução da Fila: guarda o arquivo baixado de
 * cada faixa (vídeo/áudio) por vídeo@altura e o devolve quando o mesmo vídeo
 * toca de novo. Não é download: é o buffer que já foi baixado para tocar.
 */
class BufferStoreTest {

    @TempDir
    Path tempDir;

    private static byte[] data(int size, int seed) {
        byte[] b = new byte[size];
        for (int i = 0; i < size; i++) {
            b[i] = (byte) (i * 31 + seed);
        }
        return b;
    }

    private Path file(String name, byte[] content) throws Exception {
        Path p = tempDir.resolve("in-" + name);
        Files.write(p, content);
        return p;
    }

    @Test
    void guardaEDevolveOBufferComOTamanhoTotal() throws Exception {
        BufferStore store = new BufferStore(tempDir.resolve("tmp"));
        byte[] content = data(100_000, 1);
        assertTrue(store.put("vidABC@1080", "v", file("v", content), 900_000));
        assertEquals(1, store.count());
        assertEquals(100_000, store.sizeBytes());
        assertEquals(100_000L, store.saved().get("vidABC"));
        assertEquals(0, count(tempDir.resolve("tmp").resolve("buffer"), ".part"));

        BufferStore.Saved saved = store.take("vidABC@1080", "v", 900_000);
        assertNotNull(saved);
        assertEquals(900_000, saved.total());
        assertArrayEquals(content, Files.readAllBytes(saved.file()));
        // O arquivo sai do cache (vira .part para o relay usar) e o total é consumido.
        assertEquals(0, store.count());
        assertNull(store.take("vidABC@1080", "v", 900_000), "não é entregue duas vezes");
    }

    @Test
    void descartaQuandoOTamanhoDoVideoMudou() throws Exception {
        BufferStore store = new BufferStore(tempDir.resolve("tmp"));
        assertTrue(store.put("vidX@1080", "v", file("a", data(50_000, 2)), 500_000));
        assertNull(store.take("vidX@1080", "v", 400_000), "total menor que o buffer: descarta");
        assertEquals(0, store.count());

        assertTrue(store.put("vidY@1080", "v", file("b", data(50_000, 3)), 0));
        assertNull(store.take("vidY@1080", "v", 20_000), "buffer maior que o total informado: descarta");
        assertEquals(0, store.count());
    }

    @Test
    void naoGuardaVazioNemVideoForaDaFila() throws Exception {
        BufferStore store = new BufferStore(tempDir.resolve("tmp"), BufferStore.DEFAULT_MAX_BYTES,
                id -> id.equals("vidKEEP"));
        assertFalse(store.put("vidFORA@1080", "v", file("v1", data(10_000, 4)), 10_000));
        assertFalse(store.put("vidKEEP@1080", "v", file("v2", new byte[0]), 10_000));
        assertEquals(0, store.count());
        assertTrue(store.put("vidKEEP@1080", "v", file("v3", data(10_000, 5)), 10_000));
        assertEquals(1, store.count());
    }

    @Test
    void removeVideoApagaVideoEAudio() throws Exception {
        BufferStore store = new BufferStore(tempDir.resolve("tmp"));
        store.put("vidA@1080", "v", file("v", data(1000, 6)), 0);
        store.put("vidA@1080", "a", file("a", data(500, 7)), 0);
        store.put("vidAB@1080", "v", file("v2", data(700, 8)), 0);
        store.removeVideo("vidA");
        assertEquals(Set.of("vidAB"), store.saved().keySet());
        assertNull(store.take("vidA@1080", "a", 0), "a faixa de áudio também sai");
    }

    @Test
    void keepOnlyApagaOsQueNaoEstaoNaFila() throws Exception {
        BufferStore store = new BufferStore(tempDir.resolve("tmp"));
        store.put("vid1@1080", "v", file("1", data(1000, 9)), 0);
        store.put("vid2@1080", "v", file("2", data(1000, 10)), 0);
        store.put("vid3@720", "v", file("3", data(1000, 11)), 0);
        store.keepOnly(Set.of("vid2"));
        assertEquals(Set.of("vid2"), store.saved().keySet());
    }

    @Test
    void limiteDeEspacoApagaOsMaisAntigos() throws Exception {
        BufferStore store = new BufferStore(tempDir.resolve("tmp"), 25_000, id -> true);
        store.put("vid1@1080", "v", file("1", data(10_000, 12)), 0);
        Thread.sleep(15);
        store.put("vid2@1080", "v", file("2", data(10_000, 13)), 0);
        Thread.sleep(15);
        store.put("vid3@1080", "v", file("3", data(10_000, 14)), 0);
        assertEquals(2, store.count(), "passando do teto, o mais antigo sai");
        assertFalse(store.saved().containsKey("vid1"));
        assertTrue(store.saved().containsKey("vid3"), "o recém-guardado fica");
        assertTrue(store.sizeBytes() <= 25_000);
    }

    @Test
    void arquivosTemporariosDeExecucaoInterrompidaSaoLimpos() throws Exception {
        Path tmp = tempDir.resolve("tmp");
        Files.createDirectories(tmp.resolve("buffer"));
        Files.writeString(tmp.resolve("buffer").resolve("vidX@1080-v.1.part"), "lixo", StandardCharsets.UTF_8);
        Files.writeString(tmp.resolve("buffer").resolve("vidX@1080-v.bin"), "ok", StandardCharsets.UTF_8);
        BufferStore store = new BufferStore(tmp);
        assertEquals(1, store.count());
        assertEquals(1, count(tmp.resolve("buffer"), ".bin"));
    }

    private static long count(Path dir, String suffix) throws Exception {
        try (var list = Files.list(dir)) {
            return list.filter(p -> p.getFileName().toString().endsWith(suffix)).count();
        }
    }
}
