package br.com.palco.ytdlp;

import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class YouTubeLinksTest {

    private static void assertId(String expected, String input) {
        Optional<String> id = YouTubeLinks.extractVideoId(input);
        assertTrue(id.isPresent(), "deveria reconhecer: " + input);
        assertEquals(expected, id.get());
    }

    @Test
    void reconheceFormatosDeLinkDoYouTube() {
        assertId("dQw4w9WgXcQ", "https://www.youtube.com/watch?v=dQw4w9WgXcQ");
        assertId("dQw4w9WgXcQ", "https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=42s");
        assertId("dQw4w9WgXcQ", "https://m.youtube.com/watch?feature=share&v=dQw4w9WgXcQ");
        assertId("dQw4w9WgXcQ", "https://youtu.be/dQw4w9WgXcQ?si=abc");
        assertId("dQw4w9WgXcQ", "https://www.youtube.com/shorts/dQw4w9WgXcQ");
        assertId("dQw4w9WgXcQ", "https://www.youtube.com/live/dQw4w9WgXcQ?feature=share");
        assertId("dQw4w9WgXcQ", "https://www.youtube.com/embed/dQw4w9WgXcQ");
        assertId("dQw4w9WgXcQ", "https://music.youtube.com/watch?v=dQw4w9WgXcQ");
        assertId("dQw4w9WgXcQ", "  dQw4w9WgXcQ  ");
    }

    @Test
    void rejeitaTextosQueNaoSaoLinksDeVideo() {
        assertTrue(YouTubeLinks.extractVideoId(null).isEmpty());
        assertTrue(YouTubeLinks.extractVideoId("   ").isEmpty());
        assertTrue(YouTubeLinks.extractVideoId("https://www.youtube.com/@canal").isEmpty());
        assertTrue(YouTubeLinks.extractVideoId("https://www.youtube.com/playlist?list=PL123").isEmpty());
        assertTrue(YouTubeLinks.extractVideoId("https://example.com/watch?v=dQw4w9WgXcQ").isEmpty());
        assertTrue(YouTubeLinks.extractVideoId("abc").isEmpty());
    }
}
