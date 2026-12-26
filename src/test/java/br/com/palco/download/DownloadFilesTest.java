package br.com.palco.download;

import br.com.palco.domain.DownloadRecord;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DownloadFilesTest {

    @Test
    void reconheceSobrasDoDownload() {
        assertTrue(DownloadFiles.isLeftover(".f140.m4a"));
        assertTrue(DownloadFiles.isLeftover(".f137.mp4"));
        assertTrue(DownloadFiles.isLeftover(".f251.webm.part"));
        assertTrue(DownloadFiles.isLeftover(".m4a"));
        assertTrue(DownloadFiles.isLeftover(".m4a.part"));
        assertTrue(DownloadFiles.isLeftover(".mp4.part"));
        assertTrue(DownloadFiles.isLeftover(".ytdl"));
        assertFalse(DownloadFiles.isLeftover(".mp4"));
        assertFalse(DownloadFiles.isLeftover(""));
        assertFalse(DownloadFiles.isLeftover(null));
    }

    @Test
    void apagaAudioEPartesDoMesmoVideoEPreservaOArquivoFinal(@TempDir Path dir) throws Exception {
        String id = "dQw4w9WgXcQ";
        Path finalFile = dir.resolve("Louvor [dQw4w9WgXcQ].mp4");
        Files.writeString(finalFile, "video");
        Path audio = dir.resolve("Louvor [dQw4w9WgXcQ].f140.m4a");
        Path videoPart = dir.resolve("Louvor [dQw4w9WgXcQ].f137.mp4");
        Path partial = dir.resolve("Louvor [dQw4w9WgXcQ].mp4.part");
        Path looseAudio = dir.resolve("Louvor [dQw4w9WgXcQ].m4a");
        Path otherVideo = dir.resolve("Outro [zzzzzzzzzzz].m4a");
        Path otherFile = dir.resolve("anotacoes.txt");
        for (Path p : List.of(audio, videoPart, partial, looseAudio, otherVideo, otherFile)) {
            Files.writeString(p, "x");
        }

        List<Path> deleted = DownloadFiles.deleteLeftovers(finalFile, id);

        assertEquals(4, deleted.size());
        assertTrue(Files.exists(finalFile));
        assertFalse(Files.exists(audio));
        assertFalse(Files.exists(videoPart));
        assertFalse(Files.exists(partial));
        assertFalse(Files.exists(looseAudio));
        assertTrue(Files.exists(otherVideo), "não mexe em arquivos de outros vídeos");
        assertTrue(Files.exists(otherFile));
    }

    @Test
    void removerDownloadApagaTambemOSubtituloDeAudio(@TempDir Path dir) throws Exception {
        String id = "abcDEF12345";
        Path finalFile = dir.resolve("Culto [abcDEF12345].mp4");
        Path audio = dir.resolve("Culto [abcDEF12345].m4a");
        Files.writeString(finalFile, "video");
        Files.writeString(audio, "audio");
        DownloadStore store = new DownloadStore(dir.resolve("downloads.json"), new ObjectMapper());
        DownloadRecord record = new DownloadRecord();
        record.videoId = id;
        record.title = "Culto";
        record.path = finalFile.toAbsolutePath().toString();
        store.put(record);
        assertEquals(1, store.cleanupLeftovers());
        assertFalse(Files.exists(audio), "a limpeza ao iniciar já remove a sobra");
        assertTrue(Files.exists(finalFile));

        Files.writeString(audio, "audio");
        store.remove(id, true);
        assertFalse(Files.exists(finalFile));
        assertFalse(Files.exists(audio), "remover o vídeo apaga o .m4a junto");
    }
}
