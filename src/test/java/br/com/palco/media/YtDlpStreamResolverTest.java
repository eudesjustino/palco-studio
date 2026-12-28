package br.com.palco.media;

import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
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
    void perfilPadraoPrefereDashNaMaiorQualidade() {
        String padrao = YtDlpStreamResolver.formatSelector(1080, false);
        // primeiro da lista: DASH (vídeo + áudio em faixas separadas) em H.264 MP4 até 1080p
        assertTrue(padrao.startsWith("bv*[height<=1080][ext=mp4][vcodec^=avc1]+ba[ext=m4a]/"), padrao);
        assertTrue(padrao.contains("bv*[height<=1080][ext=mp4]+ba[ext=m4a]"), padrao);
        assertTrue(padrao.contains("bv*[height<=1080]+ba"), "aceita VP9/AV1 em webm se preciso: " + padrao);
        // o arquivo único progressivo (que no YouTube para em 720p e às vezes só tem 360p) é o ÚLTIMO recurso
        int dash = padrao.indexOf("+ba");
        int progressivo = padrao.indexOf("/b[height<=");
        assertTrue(dash >= 0 && progressivo > dash, "o progressivo só depois de todo o DASH: " + padrao);
        assertTrue(padrao.endsWith("/b"), padrao);
        // a altura máxima vale para todas as alternativas
        for (String parte : padrao.split("/")) {
            assertTrue(parte.equals("b") || parte.contains("height<=1080"), parte);
        }
    }

    @Test
    void perfilPadraoAcimaDe1080NaoPrendeOH264() {
        // acima de 1080p o YouTube só oferece VP9/AV1: preferir H.264 prenderia o
        // vídeo em 1080p mesmo com 1440p/2160p disponível
        String padrao = YtDlpStreamResolver.formatSelector(2160, false);
        assertTrue(padrao.startsWith("bv*[height<=2160][ext=mp4]+ba[ext=m4a]/bv*[height<=2160]+ba/"), padrao);
        assertFalse(padrao.contains("vcodec^=avc1"), padrao);
        for (String parte : padrao.split("/")) {
            assertTrue(parte.equals("b") || parte.contains("height<=2160"), parte);
        }
    }

    @Test
    void showAssumeORelayDaPreviaSoNoMesmoVideoOnlineENoPontoCerto() {
        // mesmo vídeo, online, show pedido no ponto em que a prévia está: aproveita o stream
        assertTrue(PlaybackService.canAdoptPreviewRelay("abc", "abc", false, true, 40_000, 40_000));
        // o botão manda o início quando a prévia está nos primeiros 2 s
        assertTrue(PlaybackService.canAdoptPreviewRelay("abc", "abc", false, true, 1_500, 0));
        // até 1 s à frente do que a prévia tocou ainda está no buffer
        assertTrue(PlaybackService.canAdoptPreviewRelay("abc", "abc", false, true, 40_000, 41_000));
        // outro vídeo: stream novo
        assertFalse(PlaybackService.canAdoptPreviewRelay("abc", "xyz", false, true, 40_000, 0));
        // prévia de arquivo local (baixado/do computador): não há relay para aproveitar
        assertFalse(PlaybackService.canAdoptPreviewRelay("abc", "abc", true, true, 40_000, 0));
        // relay com falha: o show resolve o vídeo e abre o seu
        assertFalse(PlaybackService.canAdoptPreviewRelay("abc", "abc", false, false, 40_000, 0));
        // ponto à frente do que a prévia já tem: o relay reiniciaria o download; o show abre o seu
        assertFalse(PlaybackService.canAdoptPreviewRelay("abc", "abc", false, true, 40_000, 45_000));
        // sem vídeo na prévia
        assertFalse(PlaybackService.canAdoptPreviewRelay(null, "abc", false, true, 0, 0));
        assertFalse(PlaybackService.canAdoptPreviewRelay("abc", null, false, true, 0, 0));
    }

    @Test
    void perfilCompativelTemCacheProprio() {
        String padrao = YtDlpStreamResolver.cacheKey("abc", 1080, false);
        String compat = YtDlpStreamResolver.cacheKey("abc", 1080, true);
        assertTrue(!padrao.equals(compat), padrao + " x " + compat);
        // invalidar por id apaga os dois perfis (prefixo comum)
        assertTrue(compat.startsWith("abc@"));
    }

    @Test
    void enderecoAlternativoMantemAAlturaEMudaOContainer() {
        String padrao = YtDlpStreamResolver.alternateSelector(1080, false);
        assertTrue(padrao.contains("height<=1080"), padrao);
        assertTrue(padrao.contains("ext=webm"), "o alternativo do perfil padrão tenta VP9/WebM: " + padrao);
        assertTrue(padrao.contains("+ba"), "continua DASH (vídeo + áudio): " + padrao);
        String compat = YtDlpStreamResolver.alternateSelector(720, true);
        assertTrue(compat.contains("height<=720"), compat);
        assertTrue(!compat.contains("+ba"), "o alternativo do compatível continua arquivo único: " + compat);
        // o alternativo nunca é igual ao principal
        assertTrue(!padrao.equals(YtDlpStreamResolver.formatSelector(1080, false)));
        assertTrue(!compat.equals(YtDlpStreamResolver.formatSelector(720, true)));
    }

    @Test
    void streamResolvidoGuardaChaveDePreCargaEEnderecosAlternativos() {
        ResolvedStream simples = ResolvedStream.remote("https://x/v", "https://x/a", "t", 1000);
        assertTrue(simples.mediaAlternates().isEmpty());
        assertTrue(simples.audioAlternates().isEmpty());
        assertTrue(simples.cacheKey() == null);
        ResolvedStream com = simples.withCacheKey("abc@1080")
                .withAlternates(java.util.List.of("https://x/v2"), java.util.List.of("https://x/a2"));
        assertEquals("abc@1080", com.cacheKey());
        assertEquals(java.util.List.of("https://x/v2"), com.mediaAlternates());
        assertEquals(java.util.List.of("https://x/a2"), com.audioAlternates());
        assertEquals(simples.mediaUrl(), com.mediaUrl());
        assertEquals(simples.totalBytes(), com.totalBytes());
    }

    @Test
    void degrausDaQualidadeAdaptativa() {
        assertEquals(720, PlaybackService.nextLowerHeight(1080));
        assertEquals(480, PlaybackService.nextLowerHeight(720));
        assertEquals(360, PlaybackService.nextLowerHeight(480));
        assertEquals(0, PlaybackService.nextLowerHeight(360), "360p é o piso: não desce mais");
        assertEquals(0, PlaybackService.nextLowerHeight(240));
    }

    @Test
    void degrausParaSubirAQualidadeQuandoARedeSobra() {
        assertEquals(480, PlaybackService.nextHigherHeight(360, 1080));
        assertEquals(720, PlaybackService.nextHigherHeight(480, 1080));
        assertEquals(1080, PlaybackService.nextHigherHeight(720, 1080));
        assertEquals(0, PlaybackService.nextHigherHeight(1080, 1080), "não passa do máximo da Administração");
        assertEquals(0, PlaybackService.nextHigherHeight(1080, 720), "já está acima do máximo: não sobe");
        assertEquals(720, PlaybackService.nextHigherHeight(480, 720));
        assertEquals(0, PlaybackService.nextHigherHeight(720, 720));
        assertEquals(1440, PlaybackService.nextHigherHeight(1080, 2160));
        assertEquals(2160, PlaybackService.nextHigherHeight(1440, 2160));
        assertEquals(0, PlaybackService.nextHigherHeight(2160, 2160));
        assertEquals(0, PlaybackService.nextHigherHeight(0, 1080), "sem altura definida não inventa degrau");
    }

    @Test
    void decisaoDeQualidadeSobeQuandoARedeSobra() {
        // rede 3x o necessário, buffer à frente de 20 s, 3 avisos seguidos, 10 s de vídeo
        assertEquals(720, PlaybackService.qualityTarget(3.0, 20.0, 480, 1080, true,
                10_000, 60_000, 0, 3, 0, 0, 20_000));
        // 720p → 1080p pede 2,1x a taxa do 720p (o 1080p precisa de ~1,85x mais), não "o dobro" fixo
        assertEquals(1080, PlaybackService.qualityTarget(2.2, 15.0, 720, 1080, true,
                10_000, 60_000, 0, 3, 0, 1, 20_000));
        // ainda sem avisos suficientes (2 s) ou cedo demais no vídeo
        assertEquals(0, PlaybackService.qualityTarget(3.0, 20.0, 480, 1080, true,
                10_000, 60_000, 0, 2, 0, 0, 20_000));
        assertEquals(0, PlaybackService.qualityTarget(3.0, 20.0, 480, 1080, true,
                4_000, 60_000, 0, 3, 0, 0, 20_000));
        // perto do fim (menos de 20 s por tocar), ou já subiu o limite de vezes (4)
        assertEquals(0, PlaybackService.qualityTarget(3.0, 20.0, 480, 1080, true,
                45_000, 60_000, 0, 3, 0, 0, 20_000));
        assertEquals(0, PlaybackService.qualityTarget(3.0, 20.0, 480, 1080, true,
                10_000, 60_000, 0, 3, 0, 4, 20_000));
        // um vídeo que começa em 360p consegue chegar a 1080p no mesmo vídeo (360 → 480 → 720 → 1080)
        assertEquals(480, PlaybackService.qualityTarget(3.0, 20.0, 360, 1080, true,
                10_000, 60_000, 0, 3, 0, 0, 20_000));
        assertEquals(720, PlaybackService.qualityTarget(3.0, 20.0, 480, 1080, true,
                10_000, 60_000, 0, 3, 0, 1, 20_000));
        assertEquals(1080, PlaybackService.qualityTarget(3.0, 20.0, 720, 1080, true,
                10_000, 60_000, 0, 3, 0, 2, 20_000));
        // no máximo da Administração não há para onde subir
        assertEquals(0, PlaybackService.qualityTarget(3.0, 20.0, 1080, 1080, true,
                10_000, 60_000, 0, 3, 0, 0, 20_000));
        // rede boa mas buffer à frente curto, ou folga de banda pequena
        assertEquals(0, PlaybackService.qualityTarget(3.0, 10.0, 480, 1080, true,
                10_000, 60_000, 0, 3, 0, 0, 20_000));
        assertEquals(0, PlaybackService.qualityTarget(1.6, 20.0, 480, 1080, true,
                10_000, 60_000, 0, 3, 0, 0, 20_000));
    }

    @Test
    void alturaInicialSegueOTamanhoRealDeCadaQualidade() {
        // tabela de necessidade: 1080p ≈ 550 KB/s, 720p ≈ 300 KB/s, 480p ≈ 150 KB/s, 360p ≈ 90 KB/s
        assertEquals(550_000.0, PlaybackService.needBpsFor(1080));
        assertEquals(300_000.0, PlaybackService.needBpsFor(720));
        assertEquals(150_000.0, PlaybackService.needBpsFor(480));
        assertEquals(90_000.0, PlaybackService.needBpsFor(360));
        // sem medição: começa no máximo da Administração
        assertEquals(1080, PlaybackService.startHeightFor(0, 1080));
        // 10 Mbps (1,25 MB/s): 1080p precisa de 550 KB/s x 1,3 = 715 KB/s -> começa em 1080p
        assertEquals(1080, PlaybackService.startHeightFor(1_250_000, 1080));
        // 6 Mbps (750 KB/s): ainda 1080p
        assertEquals(1080, PlaybackService.startHeightFor(750_000, 1080));
        // 5 Mbps (625 KB/s): 720p (1080p pediria 715 KB/s)
        assertEquals(720, PlaybackService.startHeightFor(625_000, 1080));
        // 2 Mbps (250 KB/s): 480p
        assertEquals(480, PlaybackService.startHeightFor(250_000, 1080));
        // 0,5 Mbps (62 KB/s): piso de 360p
        assertEquals(360, PlaybackService.startHeightFor(62_500, 1080));
        // nunca passa do máximo da Administração
        assertEquals(720, PlaybackService.startHeightFor(3_000_000, 720));
        assertEquals(480, PlaybackService.startHeightFor(3_000_000, 480));
        // folga para subir cada degrau: a taxa do PRÓXIMO degrau com margem, não o dobro fixo
        assertEquals(2.3, PlaybackService.upMargin(480, 720), 0.01);
        assertEquals(2.11, PlaybackService.upMargin(720, 1080), 0.01);
        assertEquals(1.92, PlaybackService.upMargin(360, 480), 0.01);
        assertTrue(PlaybackService.upMargin(1080, 1440) > 2.0);
    }

    @Test
    void decisaoDeQualidadeDesceQuandoARedeAperta() {
        assertEquals(720, PlaybackService.qualityTarget(0.8, 2.0, 1080, 1080, true,
                1_000, 60_000, 2, 0, 0, 0, 20_000));
        assertEquals(480, PlaybackService.qualityTarget(1.0, 0.0, 720, 1080, true,
                1_000, 60_000, 2, 0, 1, 0, 20_000));
        // um aviso só não basta; nem antes de 3,5 s de medição
        assertEquals(0, PlaybackService.qualityTarget(0.8, 2.0, 1080, 1080, true,
                1_000, 60_000, 1, 0, 0, 0, 20_000));
        assertEquals(0, PlaybackService.qualityTarget(0.8, 2.0, 1080, 1080, false,
                1_000, 60_000, 2, 0, 0, 0, 20_000));
        // respeita a espera de 15 s e o limite de 3 quedas
        assertEquals(0, PlaybackService.qualityTarget(0.8, 2.0, 1080, 1080, true,
                1_000, 60_000, 2, 0, 0, 0, 5_000));
        assertEquals(0, PlaybackService.qualityTarget(0.8, 2.0, 1080, 1080, true,
                1_000, 60_000, 2, 0, 3, 0, 20_000));
        // 360p é o piso
        assertEquals(0, PlaybackService.qualityTarget(0.5, 0.0, 360, 1080, true,
                1_000, 60_000, 2, 0, 0, 0, 20_000));
        // rede boa mas sem os avisos de queda: não desce mesmo com buffer curto
        assertEquals(0, PlaybackService.qualityTarget(3.0, 2.0, 1080, 1080, true,
                1_000, 60_000, 2, 0, 0, 0, 20_000));
    }

    @Test
    void resolucaoDeOutraAlturaDoMesmoVideoEhReaproveitada() {
        Set<String> keys = Set.of("abc@1080", "abc@720", "abc@480", "outro@1080", "abc@1080@compat", "abc@1080@cookies");
        // pediu 720: existe a altura exata? o chamador já procura a exata antes; aqui a menor >= pedida
        assertEquals("abc@720", YtDlpStreamResolver.bestOtherHeight(keys, "abc", 720, ""));
        // pediu 900: a menor altura que ainda atende é 1080 (não 720)
        assertEquals("abc@1080", YtDlpStreamResolver.bestOtherHeight(keys, "abc", 900, ""));
        // pediu 2160 (nada atende): a maior disponível
        assertEquals("abc@1080", YtDlpStreamResolver.bestOtherHeight(keys, "abc", 2160, ""));
        // compatível e plano têm sufixo próprio: não mistura perfis nem planos
        assertEquals("abc@1080@compat", YtDlpStreamResolver.bestOtherHeight(keys, "abc", 1080, "@compat"));
        assertEquals("abc@1080@cookies", YtDlpStreamResolver.bestOtherHeight(keys, "abc", 1080, "@cookies"));
        assertNull(YtDlpStreamResolver.bestOtherHeight(keys, "abc", 1080, "@mweb"));
        assertNull(YtDlpStreamResolver.bestOtherHeight(keys, "xyz", 1080, ""));
        assertNull(YtDlpStreamResolver.bestOtherHeight(Set.of(), "abc", 1080, ""));
        // pediu 360 (nada atende): a maior disponível, sem confundir com o sufixo
        assertEquals("abc@480", YtDlpStreamResolver.bestOtherHeight(Set.of("abc@480", "abc@360@compat"), "abc", 360, ""));
    }
}
