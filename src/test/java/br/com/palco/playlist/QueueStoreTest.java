package br.com.palco.playlist;

import br.com.palco.domain.Video;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class QueueStoreTest {
    private final ObjectMapper mapper = new ObjectMapper();

    private static Video youtube(String id, String title) {
        return new Video(id, title, "Canal " + id, 240, 1200L,
                "https://i.ytimg.com/vi/" + id + "/mqdefault.jpg",
                "https://www.youtube.com/watch?v=" + id, false);
    }

    private static Video localFile(Path file) {
        Video video = new Video();
        video.id = "local:" + file.toString().toLowerCase();
        video.title = "Arquivo do culto";
        video.channel = "Arquivo do computador";
        video.localPath = file.toString();
        return video;
    }

    @Test
    void savesAndRestoresTheQueueInOrderWithLabels(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("queue.json");
        Path movie = Files.writeString(dir.resolve("culto.mp4"), "video");
        PlaylistService original = new PlaylistService();
        original.add(youtube("aaaaaaaaaaa", "Louvor 1"));
        original.add(localFile(movie));
        original.add(youtube("bbbbbbbbbbb", "Louvor 2"));
        original.setLabel(2, "Mensagem: Pr. João");
        original.setCurrentIndex(1);

        QueueStore store = new QueueStore(file, mapper);
        store.attach(original);
        store.flush();
        store.close();

        assertTrue(Files.isRegularFile(file));
        PlaylistService restored = new PlaylistService();
        QueueStore reader = new QueueStore(file, mapper);
        assertEquals(3, reader.restore(restored));
        reader.close();

        assertEquals(List.of("aaaaaaaaaaa", "local:" + movie.toString().toLowerCase(), "bbbbbbbbbbb"),
                restored.items().stream().map(v -> v.id).toList());
        assertEquals("Louvor 2", restored.items().get(2).title);
        assertEquals("Mensagem: Pr. João", restored.items().get(2).label);
        assertEquals("Mensagem: Pr. João", restored.items().get(2).displayTitle());
        assertTrue(restored.items().get(1).isLocalFile());
        assertEquals(movie.toString(), restored.items().get(1).localPath);
        assertEquals(240, restored.items().get(0).durationSeconds);
        // A seleção do show não é restaurada: o operador decide de onde começar.
        assertEquals(-1, restored.currentIndex());
    }

    @Test
    void savesAutomaticallyAfterTheQueueChanges(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("queue.json");
        PlaylistService playlist = new PlaylistService();
        QueueStore store = new QueueStore(file, mapper);
        try {
            store.attach(playlist);
            playlist.add(youtube("ccccccccccc", "Automático"));
            long deadline = System.currentTimeMillis() + 3000;
            while (System.currentTimeMillis() < deadline && !Files.isRegularFile(file)) {
                Thread.sleep(50);
            }
            assertTrue(Files.isRegularFile(file), "queue.json deveria ser gravado sozinho");
            List<Video> saved = new QueueStore(file, mapper).read();
            assertEquals(1, saved.size());
            assertEquals("Automático", saved.get(0).title);
        } finally {
            store.close();
        }
    }

    @Test
    void removalAndReorderingArePersisted(@TempDir Path dir) {
        Path file = dir.resolve("queue.json");
        PlaylistService playlist = new PlaylistService();
        playlist.add(youtube("ddddddddddd", "Um"));
        playlist.add(youtube("eeeeeeeeeee", "Dois"));
        playlist.add(youtube("fffffffffff", "Três"));
        QueueStore store = new QueueStore(file, mapper);
        store.attach(playlist);
        playlist.remove(0);
        playlist.move(0, 1);
        store.flush();
        store.close();

        PlaylistService restored = new PlaylistService();
        QueueStore reader = new QueueStore(file, mapper);
        reader.restore(restored);
        reader.close();
        assertEquals(List.of("fffffffffff", "eeeeeeeeeee"), restored.items().stream().map(v -> v.id).toList());
    }

    @Test
    void dropsLocalFilesThatNoLongerExistButKeepsYoutubeVideos(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("queue.json");
        PlaylistService playlist = new PlaylistService();
        playlist.add(youtube("ggggggggggg", "Continua"));
        playlist.add(localFile(dir.resolve("apagado.mp4")));
        QueueStore store = new QueueStore(file, mapper);
        store.attach(playlist);
        store.flush();
        store.close();

        List<Video> saved = new QueueStore(file, mapper).read();
        assertEquals(1, saved.size());
        assertEquals("ggggggggggg", saved.get(0).id);
    }

    @Test
    void corruptOrMissingFileStartsEmpty(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("queue.json");
        assertTrue(new QueueStore(file, mapper).read().isEmpty());
        Files.writeString(file, "{ isto não é json");
        assertTrue(new QueueStore(file, mapper).read().isEmpty());
        PlaylistService playlist = new PlaylistService();
        assertEquals(0, new QueueStore(file, mapper).restore(playlist));
        assertTrue(playlist.items().isEmpty());
    }

    @Test
    void ignoresDuplicatesAndBlankIds(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("queue.json");
        QueueStore store = new QueueStore(file, mapper);
        store.save(List.of(youtube("hhhhhhhhhhh", "A"), youtube("hhhhhhhhhhh", "A de novo"), new Video()));
        store.close();
        List<Video> saved = new QueueStore(file, mapper).read();
        assertEquals(1, saved.size());
        assertEquals("A", saved.get(0).title);
    }

    @Test
    void jsonContainsOnlyTheFieldsNeededToRestore(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("queue.json");
        QueueStore store = new QueueStore(file, mapper);
        store.save(List.of(youtube("iiiiiiiiiii", "Enxuto")));
        store.close();
        String json = Files.readString(file);
        assertTrue(json.contains("\"id\""));
        assertTrue(json.contains("\"label\""));
        assertFalse(json.contains("displayTitle"), "getters derivados não devem ir para o arquivo");
        assertFalse(json.contains("durationLabel"));
        assertFalse(json.contains("watchUrl"));
        assertFalse(json.contains("localFile"));
    }
}
