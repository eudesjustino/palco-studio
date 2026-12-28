package br.com.palco.media;

import br.com.palco.domain.Video;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Rodada 15 — acesso ao link do YouTube:
 * <ul>
 *   <li>leitura das URLs e do {@code http_headers} que o yt-dlp devolve ({@code --print});</li>
 *   <li>planos de acesso (cookies do navegador renovados, outro cliente do YouTube)
 *       e detecção de recusa do servidor de vídeo (HTTP 403/410).</li>
 * </ul>
 */
class LinkAccessTest {

    private static Video video(String title) {
        return new Video("gkaAWyqA5-4", title, "Canal", 3600, 0L, "", "https://www.youtube.com/watch?v=gkaAWyqA5-4", false);
    }

    // ------------------------------------------------ saída do yt-dlp (--print)

    @Test
    void arquivoUnicoLeUrlECabecalhosDoFormato() {
        String out = "PALCOURL https://rr1.googlevideo.com/videoplayback?clen=1000\n"
                + "PALCOHDR {\"User-Agent\": \"TV-Samsung/1.0\", \"Accept-Language\": \"pt-BR\", \"X-Youtube-Client-Name\": \"85\"}\n"
                + "PALCOFMTS NA\n";
        YtDlpStreamResolver.FormatResult r = YtDlpStreamResolver.parseFormatOutput(out);
        assertEquals(List.of("https://rr1.googlevideo.com/videoplayback?clen=1000"), r.urls());
        assertEquals("TV-Samsung/1.0", r.videoHeaders().get("User-Agent"));
        assertEquals("85", r.videoHeaders().get("X-Youtube-Client-Name"));
        assertTrue(r.audioHeaders().isEmpty(), "arquivo único não tem faixa de áudio separada");
    }

    @Test
    void dashLeAsDuasFaIxasComOsCabecalhosDeCadaUma() {
        String out = "PALCOURL NA\n"
                + "PALCOHDR NA\n"
                + "PALCOFMTS [{\"format_id\": \"137\", \"url\": \"https://rr1.googlevideo.com/v?clen=500\", "
                + "\"http_headers\": {\"User-Agent\": \"VisionOS/1.0\", \"X-Goog\": \"v\"}}, "
                + "{\"format_id\": \"140\", \"url\": \"https://rr1.googlevideo.com/a?clen=50\", "
                + "\"http_headers\": {\"User-Agent\": \"VisionOS/1.0\", \"X-Goog\": \"a\"}}]\n";
        YtDlpStreamResolver.FormatResult r = YtDlpStreamResolver.parseFormatOutput(out);
        assertEquals(List.of("https://rr1.googlevideo.com/v?clen=500", "https://rr1.googlevideo.com/a?clen=50"), r.urls());
        assertEquals("VisionOS/1.0", r.videoHeaders().get("User-Agent"));
        assertEquals("v", r.videoHeaders().get("X-Goog"));
        assertEquals("VisionOS/1.0", r.audioHeaders().get("User-Agent"));
        assertEquals("a", r.audioHeaders().get("X-Goog"));
    }

    @Test
    void saidaSemMarcacaoUsaAsLinhasHttpComoSempre() {
        String out = "https://x/v?clen=10\nhttps://x/a?clen=2\n";
        YtDlpStreamResolver.FormatResult r = YtDlpStreamResolver.parseFormatOutput(out);
        assertEquals(2, r.urls().size());
        assertTrue(r.videoHeaders().isEmpty());
        assertTrue(YtDlpStreamResolver.parseFormatOutput("").urls().isEmpty());
        assertTrue(YtDlpStreamResolver.parseFormatOutput(null).urls().isEmpty());
    }

    @Test
    void cabecalhosQueOPedidoDefineSaoDescartados() {
        Map<String, String> h = YtDlpStreamResolver.parseHeaders("{\"User-Agent\": \"TV/1\", \"Range\": \"bytes=0-\", "
                + "\"Accept-Encoding\": \"gzip\", \"Host\": \"x\", \"Content-Length\": \"10\", \"Connection\": \"keep-alive\"}");
        assertEquals(Map.of("User-Agent", "TV/1"), h);
        assertTrue(YtDlpStreamResolver.parseHeaders("NA").isEmpty());
        assertTrue(YtDlpStreamResolver.parseHeaders("não é json").isEmpty());
    }

    @Test
    void argumentosPedemUrlECabecalhosDoFormato() {
        List<String> args = YtDlpStreamResolver.formatArgs("b[height<=1080]", AccessPlan.STANDARD);
        assertTrue(args.contains("-f"));
        assertTrue(args.contains("PALCOURL %(url)s"));
        assertTrue(args.contains("PALCOHDR %(http_headers)j"));
        assertTrue(args.contains("PALCOFMTS %(requested_formats)j"));
        assertFalse(args.contains("-g"), "as URLs agora vêm do --print, junto com os cabeçalhos");
        assertFalse(args.contains("--extractor-args"), "o plano padrão não força cliente");
    }

    @Test
    void planoComClientePedeExtractorArgsDoYouTube() {
        List<String> args = YtDlpStreamResolver.formatArgs("b", AccessPlan.client("default,-tv_samsung"));
        int i = args.indexOf("--extractor-args");
        assertTrue(i >= 0, args.toString());
        assertEquals("youtube:player_client=default,-tv_samsung", args.get(i + 1));
        List<String> cookies = YtDlpStreamResolver.formatArgs("b", AccessPlan.cookies());
        assertFalse(cookies.contains("--extractor-args"), "renovar cookies não troca de cliente");
    }

    @Test
    void userAgentCurtoParaOLog() {
        assertEquals("TV/1", YtDlpStreamResolver.shortUserAgent(Map.of("User-Agent", "TV/1")));
        assertTrue(YtDlpStreamResolver.shortUserAgent(Map.of()).contains("padrão"));
        assertTrue(YtDlpStreamResolver.shortUserAgent(Map.of("Accept", "*/*")).contains("padrão"));
    }

    // ------------------------------------------------ planos de acesso (recusa 403/410)

    @Test
    void planosDeAcessoTentamCookiesEDepoisOutrosClientes() {
        List<AccessPlan> plans = PlaybackService.accessPlans();
        assertTrue(plans.size() >= 3, "cookies + pelo menos dois clientes alternativos");
        assertTrue(plans.get(0).refreshCookies(), "primeiro passo: renovar os cookies do navegador");
        assertTrue(plans.get(1).customClient(), "depois: outro cliente do YouTube");
        assertTrue(plans.get(1).playerClient().startsWith("default,-"), "prefere a forma default,-cliente: "
                + plans.get(1).playerClient());
        for (AccessPlan p : plans) {
            assertFalse(p.standard());
            assertFalse(p.label().isBlank());
            assertFalse(p.slug().isBlank());
        }
        assertEquals(AccessPlan.STANDARD, PlaybackService.accessPlan(0));
        assertEquals(plans.get(0), PlaybackService.accessPlan(1));
        assertEquals(plans.get(plans.size() - 1), PlaybackService.accessPlan(plans.size()));
        assertEquals(plans.get(plans.size() - 1), PlaybackService.accessPlan(99), "acima do total fica no último");
        assertEquals(plans.size() + 1, PlaybackService.accessSteps(), "o padrão + os planos alternativos");
    }

    @Test
    void chaveDeCacheSeparaOsPlanosDeAcesso() {
        assertEquals("", AccessPlan.STANDARD.slug());
        assertEquals("cookies", AccessPlan.cookies().slug());
        assertEquals("cli-default_tv_samsung", AccessPlan.client("default,-tv_samsung").slug());
        assertTrue(AccessPlan.client("web_safari").slug().startsWith("cli-web_safari"));
        assertTrue(AccessPlan.cookies().label().contains("cookies"));
        assertTrue(AccessPlan.client("mweb").label().contains("mweb"));
    }

    @Test
    void reconheceRecusaDoServidorDeVideo() {
        assertTrue(PlaybackService.isLinkRefused("servidor de vídeo recusou o link (HTTP 403)"));
        assertTrue(PlaybackService.isLinkRefused("servidor de vídeo recusou o link (HTTP 410)"));
        assertTrue(PlaybackService.isLinkRefused("HTTP 403 Forbidden"));
        assertTrue(PlaybackService.isLinkRefused("O YouTube pediu uma verificação anti-bot."));
        assertTrue(PlaybackService.isLinkRefused("ERROR: Sign in to confirm you're not a bot"));
        assertFalse(PlaybackService.isLinkRefused("HTTP 503 Service Unavailable"));
        assertFalse(PlaybackService.isLinkRefused("O YouTube demorou demais para liberar o vídeo."));
        assertFalse(PlaybackService.isLinkRefused(""));
        assertFalse(PlaybackService.isLinkRefused(null));
    }

    @Test
    void mensagemFinalDeRecusaExplicaOQueFoiTentadoEPedeODownload() {
        String show = PlaybackService.refusedFailureMessage(video("1 HORA DE ADORADORES 5"));
        assertTrue(show.contains("1 HORA DE ADORADORES 5"), show);
        assertTrue(show.contains("403"), show);
        assertTrue(show.contains("cookies do navegador"), show);
        assertTrue(show.contains("outros clientes"), show);
        assertTrue(show.contains("Fila"), show);
        String preview = PlaybackService.refusedPreviewMessage(video("Teste"));
        assertTrue(preview.contains("prévia"), preview);
        assertTrue(preview.contains("Fila"), preview);
    }

    @Test
    void recusaChegandoPeloErroDoPlayerTambemEntraNaEscadaDeAcesso() {
        // 403/410 que chega pelo erro do player (relay já aberto) conta como recusa
        assertTrue(PlaybackService.refusedFailure("O player reportou erro ao reproduzir o vídeo.",
                "servidor de vídeo recusou o link (HTTP 403)"));
        assertTrue(PlaybackService.refusedFailure("O servidor de vídeo recusou o link.", null));
        // erro genérico de rede/player não é recusa: segue a troca de formato
        assertFalse(PlaybackService.refusedFailure("O player reportou erro ao reproduzir o vídeo.", null));
        assertFalse(PlaybackService.refusedFailure("O player reportou erro ao reproduzir o vídeo.",
                "vídeo: conexão caiu"));
        assertFalse(PlaybackService.refusedFailure("", ""));
    }

    @Test
    void prazoTotalDeInicioValeParaAsRetentativas() {
        // mesmo pedido (token), show ativo e ainda carregando: o prazo dispara
        assertTrue(PlaybackService.deadlineApplies(7L, 7L, true, true));
        // pedido novo (outro token): o prazo antigo não vale
        assertFalse(PlaybackService.deadlineApplies(7L, 8L, true, true));
        // já começou a tocar (loading=false) ou show encerrado: não dispara
        assertFalse(PlaybackService.deadlineApplies(7L, 7L, true, false));
        assertFalse(PlaybackService.deadlineApplies(7L, 7L, false, true));
    }

    // ------------------------------------------------ ResolvedStream com cabeçalhos

    @Test
    void streamResolvidoGuardaCabecalhosEPreservaNasCopiaS() {
        Map<String, String> v = Map.of("User-Agent", "TV/1");
        Map<String, String> a = Map.of("User-Agent", "TV/1", "X-Faixa", "audio");
        ResolvedStream s = ResolvedStream.remote("https://x/v", "https://x/a", "t", 1000).withHeaders(v, a);
        assertEquals("TV/1", s.mediaHeaders().get("User-Agent"));
        assertEquals("audio", s.audioHeaders().get("X-Faixa"));
        ResolvedStream k = s.withCacheKey("abc@1080");
        assertEquals("TV/1", k.mediaHeaders().get("User-Agent"), "withCacheKey preserva os cabeçalhos");
        assertEquals("audio", k.audioHeaders().get("X-Faixa"));
        ResolvedStream alt = k.withAlternates(List.of("https://x/v2"), List.of("https://x/a2"));
        assertEquals("TV/1", alt.mediaHeaders().get("User-Agent"), "withAlternates preserva os cabeçalhos");
        assertEquals("audio", alt.audioHeaders().get("X-Faixa"));
        // construtor antigo de 8 campos continua funcionando, sem cabeçalhos
        ResolvedStream antigo = new ResolvedStream("https://x/v", null, null, "t", 0, "k", List.of(), List.of());
        assertTrue(antigo.mediaHeaders().isEmpty());
        assertTrue(antigo.audioHeaders().isEmpty());
        assertNull(antigo.audioUrl());
    }
}
