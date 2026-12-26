package br.com.palco.thumbnail;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ThumbnailServiceTest {

    @TempDir
    Path dir;

    private Path thumb(String name, int ageDays, int sizeBytes) throws Exception {
        Path file = dir.resolve(name);
        Files.write(file, new byte[sizeBytes]);
        Files.setLastModifiedTime(file, FileTime.fromMillis(System.currentTimeMillis() - ageDays * 24L * 3600L * 1000L));
        return file;
    }

    @Test
    void apagaMiniaturasAntigasEMantemAsRecentes() throws Exception {
        Path old = thumb("aaaaaaaaaaa.jpg", ThumbnailService.MAX_AGE_DAYS + 1, 1000);
        Path recent = thumb("bbbbbbbbbbb.jpg", 2, 1000);
        ThumbnailService service = new ThumbnailService(dir);
        int removed = service.cleanupCache();
        assertEquals(1, removed);
        assertFalse(Files.exists(old));
        assertTrue(Files.exists(recent));
        service.shutdown();
    }

    @Test
    void apagaRestosDeDownloadAntigos() throws Exception {
        Path stale = thumb("ccccccccccc.jpg.part-12", 2, 100);
        Path fresh = thumb("ddddddddddd.jpg.part-13", 0, 100);
        ThumbnailService service = new ThumbnailService(dir);
        service.cleanupCache();
        assertFalse(Files.exists(stale));
        assertTrue(Files.exists(fresh));
        service.shutdown();
    }

    @Test
    void limitaAQuantidadeDeArquivosApagandoOsMaisAntigos() throws Exception {
        int total = ThumbnailService.MAX_DISK_FILES + 5;
        for (int i = 0; i < total; i++) {
            thumb(String.format("v%010d.jpg", i), 3, 100);
        }
        ThumbnailService service = new ThumbnailService(dir);
        int removed = service.cleanupCache();
        assertEquals(5, removed);
        try (var stream = Files.list(dir)) {
            assertEquals(ThumbnailService.MAX_DISK_FILES, stream.count());
        }
        service.shutdown();
    }
}
