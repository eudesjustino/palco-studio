package br.com.palco.ytdlp;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Log do runtime de JavaScript (rodada 13): cada chamada ao yt-dlp registra
 * quando o runtime foi chamado e qual runtime foi usado, sem despejar URLs
 * gigantes nem argumentos longos demais no palco.log.
 */
class YtDlpJsLogTest {

    @Test
    void descreveOsRuntimesNaOrdemEmQueSaoPassados() {
        List<String> js = List.of("--js-runtimes", "node:/usr/bin/node", "--js-runtimes", "quickjs:/opt/palco/qjs");
        assertEquals("node:/usr/bin/node, quickjs:/opt/palco/qjs", YtDlp.describeJsRuntimes(js));
        assertEquals("deno", YtDlp.describeJsRuntimes(List.of("--js-runtimes", "deno")));
        assertEquals("", YtDlp.describeJsRuntimes(List.of()));
        assertEquals("", YtDlp.describeJsRuntimes(null));
    }

    @Test
    void resumoDosArgumentosEscondeAsUrlsECortaOTamanho() {
        List<String> args = new ArrayList<>(List.of("-f", "bv*+ba/b", "-g",
                "https://rr1---sn-abc.googlevideo.com/videoplayback?expire=1&sig=assinatura-gigante&itag=137",
                "https://www.youtube.com/watch?v=dQw4w9WgXcQ"));
        String text = YtDlp.summarizeArgs(args);
        assertFalse(text.contains("https://"), "a URL vira só host+caminho no log: " + text);
        assertFalse(text.contains("assinatura-gigante"), "a query da URL (assinatura) não vai para o log");
        assertFalse(text.contains("expire=1"));
        assertTrue(text.contains("rr1---sn-abc.googlevideo.com/videoplayback"), "o host ainda identifica o servidor");
        assertTrue(text.contains("youtube.com/watch"), "o link do vídeo fica curto: " + text);
        assertTrue(text.contains("-f bv*+ba/b -g"), "os parâmetros do yt-dlp continuam visíveis: " + text);
        assertTrue(text.length() <= 201);

        List<String> longos = new ArrayList<>();
        for (int i = 0; i < 80; i++) {
            longos.add("--parametro-comprido-" + i);
        }
        String cortado = YtDlp.summarizeArgs(longos);
        assertEquals(201, cortado.length(), "corta em 200 caracteres com reticências");
        assertTrue(cortado.endsWith("…"));
        assertEquals("", YtDlp.summarizeArgs(List.of()));
    }
}
