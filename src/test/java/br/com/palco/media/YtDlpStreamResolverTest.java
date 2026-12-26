package br.com.palco.media;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class YtDlpStreamResolverTest {
    @Test
    void leTamanhoDoArquivoDoParametroClenDaUrl() {
        String url = "https://rr2---sn.googlevideo.com/videoplayback?expire=1&itag=398&clen=17593076&dur=213.040";
        assertEquals(17593076L, YtDlpStreamResolver.contentLength(url));
    }

    @Test
    void semClenOuUrlInvalidaRetornaZero() {
        assertEquals(0L, YtDlpStreamResolver.contentLength("https://exemplo.com/video.mp4"));
        assertEquals(0L, YtDlpStreamResolver.contentLength("https://exemplo.com/v?clen=abc"));
        assertEquals(0L, YtDlpStreamResolver.contentLength(null));
    }

    @Test
    void streamRemotoGuardaTamanhoTotal() {
        ResolvedStream stream = ResolvedStream.remote("https://x/v?clen=10", null, "t", 1000);
        assertTrue(stream.hasTotalBytes());
        assertEquals(1000L, stream.totalBytes());
        assertEquals(0L, ResolvedStream.local(java.nio.file.Path.of("/tmp/a.mp4"), "t").totalBytes());
    }

    @Test
    void perfilCompativelPedeMp4H264Unico() {
        String compat = YtDlpStreamResolver.formatSelector(720, true);
        // primeiro da lista: arquivo único MP4 com H.264 (o que o VLC 3 abre sempre)
        assertTrue(compat.startsWith("b[ext=mp4][vcodec^=avc1][height<=720]"), compat);
        assertTrue(!compat.contains("+ba"), compat);
        // e nunca fica sem alternativa: termina aceitando qualquer formato
        assertTrue(compat.endsWith("/b"), compat);
    }

    @Test
    void perfilPadraoContinuaPriorizandoProgressivoMp4() {
        String padrao = YtDlpStreamResolver.formatSelector(1080, false);
        assertTrue(padrao.startsWith("b[height<=1080][ext=mp4]"), padrao);
        assertTrue(padrao.contains("bv*[height<=1080][ext=mp4]+ba[ext=m4a]"), padrao);
    }

    @Test
    void perfilCompativelTemCacheProprio() {
        String padrao = YtDlpStreamResolver.cacheKey("abc", 1080, false);
        String compat = YtDlpStreamResolver.cacheKey("abc", 1080, true);
        assertTrue(!padrao.equals(compat), padrao + " x " + compat);
        // invalidar por id apaga os dois perfis (prefixo comum)
        assertTrue(compat.startsWith("abc@"));
    }
}
