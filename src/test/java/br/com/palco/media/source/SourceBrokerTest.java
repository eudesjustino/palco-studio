package br.com.palco.media.source;

import br.com.palco.core.ProcessRunner;
import br.com.palco.domain.Video;
import br.com.palco.media.AccessPlan;
import br.com.palco.media.ResolvedStream;
import br.com.palco.media.StreamResolutionException;
import br.com.palco.media.StreamResolver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SourceBroker: ordem de planos por saúde, plano grudado persistido, hedge
 * (paralelo quando o primeiro demora), pré-resolução e registro de saúde.
 */
class SourceBrokerTest {

    @TempDir
    Path dir;

    /** Resolvedor falso: anota cada chamada (plano, altura, compatível) e responde conforme o roteiro. */
    static class FakeResolver implements StreamResolver {
        final List<String> calls = Collections.synchronizedList(new ArrayList<>());
        final List<Integer> heights = Collections.synchronizedList(new ArrayList<>());
        final List<Boolean> compatibles = Collections.synchronizedList(new ArrayList<>());
        volatile BiFunction<AccessPlan, BooleanSupplier, ResolvedStream> behavior =
                (p, c) -> ResolvedStream.remote("https://v.test/" + SourceBroker.slugOf(p), "https://a.test/x", "Vídeo");

        @Override
        public ResolvedStream resolve(Video video) {
            calls.add("resolve");
            return ResolvedStream.remote("https://v.test/plain", "https://a.test/x", "Vídeo");
        }

        @Override
        public ResolvedStream resolveQuality(Video video, int maxHeight, BooleanSupplier cancelled) {
            calls.add("quality:" + maxHeight);
            return behavior.apply(AccessPlan.STANDARD, cancelled);
        }

        @Override
        public ResolvedStream resolveQuality(Video video, int maxHeight, BooleanSupplier cancelled, AccessPlan plan) {
            calls.add(SourceBroker.slugOf(plan));
            heights.add(maxHeight);
            compatibles.add(false);
            return behavior.apply(plan, cancelled);
        }

        @Override
        public ResolvedStream resolveCompatible(Video video, BooleanSupplier cancelled, AccessPlan plan) {
            calls.add("compat:" + SourceBroker.slugOf(plan));
            compatibles.add(true);
            return behavior.apply(plan, cancelled);
        }

        @Override
        public ResolvedStream resolveCompatible(Video video, BooleanSupplier cancelled) {
            calls.add("compat");
            return behavior.apply(AccessPlan.STANDARD, cancelled);
        }
    }

    private static Video video(String id) {
        return new Video(id, "Título", "Canal", 300, 10L, "", "https://www.youtube.com/watch?v=" + id, false);
    }

    private SourceHealthStore health() {
        return new SourceHealthStore(dir.resolve("source-health.json"));
    }

    // ------------------------------------------------------------------ ordem e escada

    @Test
    void ordemCanonicaSemHistorico() {
        SourceBroker b = new SourceBroker(new FakeResolver(), health());
        List<AccessPlan> all = SourceBroker.allPlans();
        assertEquals(5, all.size());
        assertEquals(AccessPlan.STANDARD, all.get(0));
        assertEquals(AccessPlan.cookies(), all.get(1));
        assertEquals(SourceBroker.canonicalPlans(), all.subList(1, all.size()));
        assertEquals(all, b.planOrder(), "sem histórico, ordem canônica");
        assertEquals(all, b.ladder());
        assertEquals(b.steps(), 5);
        assertEquals(AccessPlan.STANDARD, b.planAt(0));
        assertEquals(AccessPlan.cookies(), b.planAt(1));
        assertEquals(all.get(4), b.planAt(4));
        assertEquals(all.get(4), b.planAt(99), "acima do total fica no último");
        assertEquals(AccessPlan.STANDARD, b.planAt(-3));
        assertEquals(0, b.indexOf(AccessPlan.STANDARD));
        assertEquals(1, b.indexOf(AccessPlan.cookies()));
        assertEquals(2, b.indexOf(AccessPlan.client("default,-tv_samsung")));
        assertEquals(4, b.indexOf(AccessPlan.client("mweb")));
        assertEquals(-1, b.indexOf(AccessPlan.client("cliente-que-não-existe")));
    }

    @Test
    void planoGrudadoVemPrimeiroNaOrdemENaEscada() {
        SourceHealthStore h = health();
        h.stick("cookies");
        SourceBroker b = new SourceBroker(new FakeResolver(), h);
        assertEquals(AccessPlan.cookies(), b.planOrder().get(0));
        assertEquals(AccessPlan.cookies(), b.ladder().get(0));
        assertEquals(AccessPlan.STANDARD, b.ladder().get(1), "os demais mantêm a ordem canônica");
        assertEquals(AccessPlan.cookies(), b.planAt(0));
        assertEquals(0, b.indexOf(AccessPlan.cookies()));
        assertEquals(1, b.indexOf(AccessPlan.STANDARD));
        assertEquals(5, b.planOrder().size(), "nenhum plano some da ordem");
        assertEquals(5, b.ladder().size());
    }

    @Test
    void planoDeCastigoVaiParaOFimSemSairDaOrdem() {
        SourceHealthStore h = health();
        h.recordFailure("cookies", true);
        SourceBroker b = new SourceBroker(new FakeResolver(), h);
        assertEquals(5, b.planOrder().size());
        assertEquals(AccessPlan.cookies(), b.planOrder().get(4), "de castigo fica por último");
        assertEquals(AccessPlan.STANDARD, b.planOrder().get(0));
        assertEquals(AccessPlan.cookies(), b.ladder().get(1), "a escada não muda: um passo dado não troca de plano");
    }

    @Test
    void planoGrudadoDeCastigoNaoFicaEmPrimeiro() {
        SourceHealthStore h = health();
        h.stick("cookies");
        h.recordFailure("cookies", true);
        SourceBroker b = new SourceBroker(new FakeResolver(), h);
        assertEquals("", h.sticky(), "a recusa limpa o grudo");
        assertEquals(AccessPlan.STANDARD, b.planOrder().get(0));
        assertEquals(AccessPlan.cookies(), b.planOrder().get(4));
    }

    // ------------------------------------------------------------------ resolução

    @Test
    void primeiroPlanoBomResolveESoEleEhChamado() {
        FakeResolver fake = new FakeResolver();
        SourceBroker b = new SourceBroker(fake, health(), 5_000);
        ResolvedStream s = b.resolve(video("vidOK000001"));
        assertTrue(s.mediaUrl().endsWith("/standard"));
        assertEquals(List.of("standard"), fake.calls);
        assertEquals(List.of(1080), fake.heights, "usa a altura padrão informada");
        assertEquals(1, b.health().snapshot().get("standard").successes());
        assertEquals("", b.health().sticky(), "o acesso padrão não vira plano grudado");
        assertEquals(0, b.lastWinIndex("vidOK000001", -1));
        assertEquals(7, b.lastWinIndex("outro", 7), "sem registro usa o fallback");
    }

    @Test
    void alturaPedidaChegaAoResolvedorEZeroUsaAPadrao() {
        FakeResolver fake = new FakeResolver();
        SourceBroker b = new SourceBroker(fake, health(), 5_000, () -> 720);
        b.resolve(video("v1"));
        assertEquals(List.of(720), fake.heights);
        b.resolveQuality(video("v2"), 480, () -> false);
        assertEquals(List.of(720, 480), fake.heights);
        b.resolveQuality(video("v3"), 0, () -> false);
        assertEquals(List.of(720, 480, 720), fake.heights);
        b.resolveQuality(video("v4"), 50, () -> false);
        assertEquals(144, fake.heights.get(3), "nunca pede menos que 144p");
    }

    @Test
    void recusaNoPrimeiroPassaParaOCookiesEOCookiesViraOGrudo() {
        FakeResolver fake = new FakeResolver();
        fake.behavior = (p, c) -> {
            if (p.standard()) {
                throw new StreamResolutionException("O servidor de vídeo recusou o link (HTTP 403)");
            }
            return ResolvedStream.remote("https://v.test/ok", "https://a.test/x", "Vídeo");
        };
        SourceBroker b = new SourceBroker(fake, health(), 5_000);
        ResolvedStream s = b.resolve(video("vid40300001"));
        assertTrue(s.mediaUrl().endsWith("/ok"));
        assertEquals(List.of("standard", "cookies"), fake.calls, "uma falha imediata já libera o próximo");
        assertEquals("cookies", b.health().sticky());
        assertTrue(b.health().blocked("standard"), "recusa do servidor = castigo na hora");
        assertEquals(1, b.health().snapshot().get("cookies").successes());
        assertEquals(0, b.lastWinIndex("vid40300001", -1), "o vencedor vira o passo 0 da escada (plano grudado)");
        assertEquals(AccessPlan.cookies(), b.planOrder().get(0), "a próxima resolução começa pelo grudado");
    }

    @Test
    void segundaResolucaoComecaPeloPlanoGrudadoEAcertaLadder() {
        FakeResolver fake = new FakeResolver();
        fake.behavior = (p, c) -> {
            if (p.standard()) {
                throw new StreamResolutionException("O servidor de vídeo recusou o link (HTTP 410)");
            }
            return ResolvedStream.remote("https://v.test/ok", "https://a.test/x", "Vídeo");
        };
        SourceBroker b = new SourceBroker(fake, health(), 5_000);
        b.resolve(video("vid40300002"));
        fake.calls.clear();
        ResolvedStream s = b.resolve(video("vid40300003"));
        assertTrue(s.mediaUrl().endsWith("/ok"));
        assertEquals(List.of("cookies"), fake.calls, "com o grudo, o acesso padrão nem é tentado");
        assertEquals(0, b.lastWinIndex("vid40300003", -1));
    }

    @Test
    void planoGrudadoPersisteEntreInstancias() {
        FakeResolver fake = new FakeResolver();
        fake.behavior = (p, c) -> {
            if (!SourceBroker.slugOf(p).equals("cookies")) {
                throw new StreamResolutionException("HTTP 403");
            }
            return ResolvedStream.remote("https://v.test/ok", "https://a.test/x", "Vídeo");
        };
        Path file = dir.resolve("source-health.json");
        SourceBroker first = new SourceBroker(fake, new SourceHealthStore(file), 5_000);
        first.resolve(video("v1"));

        FakeResolver fake2 = new FakeResolver();
        SourceBroker second = new SourceBroker(fake2, new SourceHealthStore(file), 5_000);
        assertEquals(AccessPlan.cookies(), second.planOrder().get(0));
        second.resolve(video("v2"));
        assertEquals(List.of("cookies"), fake2.calls, "o app reaberto já começa pelo plano que funcionou");
    }

    @Test
    void falhaQueNaoEhRecusaNaoBloqueiaNaPrimeira() {
        FakeResolver fake = new FakeResolver();
        AtomicInteger standardTries = new AtomicInteger();
        fake.behavior = (p, c) -> {
            if (p.standard() && standardTries.incrementAndGet() == 1) {
                throw new StreamResolutionException("yt-dlp: tempo esgotado");
            }
            return ResolvedStream.remote("https://v.test/ok", "https://a.test/x", "Vídeo");
        };
        SourceBroker b = new SourceBroker(fake, health(), 5_000);
        b.resolve(video("v1"));
        assertEquals(1, b.health().snapshot().get("standard").consecutiveFailures());
        assertFalse(b.health().blocked("standard"), "uma falha comum não manda para o castigo");
        assertEquals(List.of("standard", "cookies"), fake.calls);
    }

    @Test
    void hedgeDisparaQuandoOPrimeiroDemoraEValeOPrimeiroQueResponde() throws Exception {
        FakeResolver fake = new FakeResolver();
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch standardStarted = new CountDownLatch(1);
        fake.behavior = (p, c) -> {
            if (p.standard()) {
                standardStarted.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                if (c.getAsBoolean()) {
                    throw new ProcessRunner.CancelledException();
                }
                return ResolvedStream.remote("https://v.test/standard-tarde", "https://a.test/x", "Vídeo");
            }
            return ResolvedStream.remote("https://v.test/cookies-rapido", "https://a.test/x", "Vídeo");
        };
        SourceBroker b = new SourceBroker(fake, health(), 120);
        long t0 = System.nanoTime();
        ResolvedStream s = b.resolve(video("vidHedge001"));
        long ms = (System.nanoTime() - t0) / 1_000_000L;
        release.countDown();
        assertTrue(s.mediaUrl().endsWith("/cookies-rapido"), "o plano em paralelo venceu");
        assertTrue(standardStarted.await(2, TimeUnit.SECONDS));
        assertTrue(ms < 3_000, "não esperou o primeiro plano travar: " + ms + " ms");
        assertEquals(List.of("standard", "cookies"), fake.calls.subList(0, 2));
        assertEquals("cookies", b.health().sticky(), "quem venceu o hedge vira o grudo");
    }

    @Test
    void primeiroPlanoQueRespondeDentroDoPrazoNaoChamaSegundo() throws Exception {
        FakeResolver fake = new FakeResolver();
        fake.behavior = (p, c) -> {
            if (p.standard()) {
                sleep(40);
                return ResolvedStream.remote("https://v.test/standard", "https://a.test/x", "Vídeo");
            }
            return ResolvedStream.remote("https://v.test/outro", "https://a.test/x", "Vídeo");
        };
        SourceBroker b = new SourceBroker(fake, health(), 5_000);
        ResolvedStream s = b.resolve(video("v1"));
        assertTrue(s.mediaUrl().endsWith("/standard"));
        Thread.sleep(100);
        assertEquals(List.of("standard"), fake.calls, "sem demora, hedge não é acionado");
    }

    @Test
    void todosOsPlanosFalhamDevolveAUltimaFalhaEMarcaTodos() {
        FakeResolver fake = new FakeResolver();
        AtomicInteger n = new AtomicInteger();
        fake.behavior = (p, c) -> {
            throw new StreamResolutionException("falha " + n.incrementAndGet() + " no plano " + SourceBroker.slugOf(p));
        };
        SourceBroker b = new SourceBroker(fake, health(), 5_000);
        StreamResolutionException e = assertThrows(StreamResolutionException.class, () -> b.resolve(video("v1")));
        assertTrue(e.getMessage().startsWith("falha 5"), "devolve a falha do último plano: " + e.getMessage());
        assertEquals(5, fake.calls.size(), "passou por todos os planos");
        assertTrue(b.health().snapshot().get("standard").consecutiveFailures() >= 1);
    }

    @Test
    void cancelamentoAntesDeComecarLancaCancelled() {
        FakeResolver fake = new FakeResolver();
        SourceBroker b = new SourceBroker(fake, health(), 5_000);
        assertThrows(ProcessRunner.CancelledException.class,
                () -> b.resolveBest(video("v1"), 1080, false, () -> true));
        assertTrue(fake.calls.isEmpty());
    }

    @Test
    void cancelamentoNoMeioInterrompeOPrimeiroPlano() throws Exception {
        FakeResolver fake = new FakeResolver();
        fake.behavior = (p, c) -> {
            while (!c.getAsBoolean()) {
                sleep(10);
            }
            throw new ProcessRunner.CancelledException();
        };
        SourceBroker b = new SourceBroker(fake, health(), 5_000);
        long t0 = System.nanoTime();
        assertThrows(ProcessRunner.CancelledException.class, () -> b.resolveBest(video("v1"), 1080, false,
                () -> (System.nanoTime() - t0) / 1_000_000L > 100));
        assertTrue((System.nanoTime() - t0) / 1_000_000L < 3_000);
    }

    @Test
    void planoPedidoUsaSoEleECompativelChamaResolveCompatible() {
        FakeResolver fake = new FakeResolver();
        SourceBroker b = new SourceBroker(fake, health(), 5_000);
        AccessPlan plan = AccessPlan.client("web_safari");
        b.resolveQuality(video("v1"), 720, () -> false, plan);
        assertEquals(List.of(plan.slug()), fake.calls);
        assertEquals(List.of(720), fake.heights);
        assertEquals(List.of(false), fake.compatibles);

        b.resolveCompatible(video("v2"), () -> false, plan);
        assertEquals("compat:" + plan.slug(), fake.calls.get(1));
        assertEquals(Boolean.TRUE, fake.compatibles.get(1));

        fake.calls.clear();
        b.resolveCompatible(video("v3"));
        assertEquals("compat:standard", fake.calls.get(0),
                "resolveCompatible sem plano usa o melhor plano disponível; o plano pedido na mão só gruda quando toca");
    }

    @Test
    void planoPedidoQueFalhaContaContraASaude() {
        FakeResolver fake = new FakeResolver();
        fake.behavior = (p, c) -> {
            throw new StreamResolutionException("HTTP 403");
        };
        SourceBroker b = new SourceBroker(fake, health(), 5_000);
        assertThrows(StreamResolutionException.class,
                () -> b.resolveQuality(video("v1"), 720, () -> false, AccessPlan.cookies()));
        assertTrue(b.health().blocked("cookies"));
        assertEquals(1, fake.calls.size(), "o plano pedido não dispara hedge nem escada");
    }

    // ------------------------------------------------------------------ saúde e prefetch

    @Test
    void noteRefusedEContaContraNoteWorkedGrudaOPlanoQueTocou() {
        SourceBroker b = new SourceBroker(new FakeResolver(), health());
        b.noteRefused(AccessPlan.STANDARD);
        assertTrue(b.health().blocked("standard"));
        b.noteRefused(AccessPlan.client("mweb"));
        assertEquals("", b.health().sticky(), "recusar o padrão não gruda nada");
        assertTrue(b.health().blocked("cli-mweb"));

        b.noteWorked(AccessPlan.client("web_safari"));
        assertEquals("cli-web_safari", b.health().sticky(), "o plano que tocou vira o preferido");
        assertEquals(AccessPlan.client("web_safari"), b.planOrder().get(0));
        b.noteWorked(AccessPlan.STANDARD);
        assertEquals("cli-web_safari", b.health().sticky(), "o padrão não desfaz o grudo");
        b.noteWorked(AccessPlan.client("mweb"));
        assertEquals("cli-mweb", b.health().sticky(), "outro plano que também tocou assume o grudo");
        assertTrue(b.health().blocked("cli-mweb"), "grudado de castigo continua atrás dos outros na ordem");
        List<AccessPlan> order = b.planOrder();
        assertEquals(AccessPlan.cookies(), order.get(0), "de castigo, o grudado espera a vez atrás dos saudáveis");
        assertEquals(5, order.size());
        assertTrue(order.indexOf(AccessPlan.client("mweb")) >= 3);
    }

    @Test
    void planoDaEscadaQueSoResolveuNaoGrudaAteTocar() {
        FakeResolver fake = new FakeResolver();
        SourceBroker b = new SourceBroker(fake, health(), 5_000);
        b.resolveQuality(video("v1"), 1080, () -> false, AccessPlan.cookies());
        assertEquals("", b.health().sticky(), "resolver o link não basta: o servidor de vídeo ainda pode recusar");
        assertEquals(1, b.health().snapshot().get("cookies").successes());
        b.noteWorked(AccessPlan.cookies());
        assertEquals("cookies", b.health().sticky(), "tocou: agora sim vira o plano preferido");
    }

    @Test
    void prefetchAquecePeloPlanoQueSeraoTentadoPrimeiro() throws Exception {
        FakeResolver fake = new FakeResolver();
        SourceHealthStore h = health();
        h.stick("cookies");
        SourceBroker b = new SourceBroker(fake, h, 5_000);
        b.prefetch(video("vidPref0001"));
        long deadline = System.currentTimeMillis() + 3_000;
        while (fake.calls.isEmpty() && System.currentTimeMillis() < deadline) {
            sleep(10);
        }
        assertEquals(List.of("cookies"), fake.calls, "o prefetch já usa o plano grudado");
        assertEquals("cookies", b.health().sticky());
        assertEquals(1, b.health().snapshot().get("cookies").successes());

        fake.calls.clear();
        Video local = video("local");
        local.localPath = "/tmp/nao-existe.mp4";
        b.prefetch(local);
        Thread.sleep(60);
        assertTrue(fake.calls.isEmpty(), "arquivo local não precisa de pré-resolução");
    }

    @Test
    void prefetchQueFalhaNaoVazaExcecao() throws Exception {
        FakeResolver fake = new FakeResolver();
        fake.behavior = (p, c) -> {
            throw new StreamResolutionException("sem rede");
        };
        SourceBroker b = new SourceBroker(fake, health(), 5_000);
        b.prefetch(video("vidPref0002"));
        long deadline = System.currentTimeMillis() + 3_000;
        while (b.health().snapshot().isEmpty() && System.currentTimeMillis() < deadline) {
            sleep(10);
        }
        assertFalse(b.health().snapshot().isEmpty(), "a falha do prefetch foi registrada sem derrubar nada");
    }

    @Test
    void invalidateEJsRuntimeRepassamAoResolvedorDeVerdade() {
        List<String> invalidated = Collections.synchronizedList(new ArrayList<>());
        StreamResolver delegate = new FakeResolver() {
            @Override
            public void invalidate(String videoId) {
                invalidated.add(videoId);
            }

            @Override
            public boolean jsRuntimeReady() {
                return false;
            }
        };
        SourceBroker b = new SourceBroker(delegate, health());
        b.invalidate("abc");
        assertEquals(List.of("abc"), invalidated);
        assertFalse(b.jsRuntimeReady());
    }

    @Test
    void reconheceTextosDeRecusaDoServidorDeVideo() {
        assertTrue(SourceBroker.isRefused("O servidor de vídeo recusou o link (HTTP 403)"));
        assertTrue(SourceBroker.isRefused("HTTP 410 Gone"));
        assertTrue(SourceBroker.isRefused("Forbidden"));
        assertTrue(SourceBroker.isRefused("o servidor de vídeo recusou o link"));
        assertFalse(SourceBroker.isRefused(null));
        assertFalse(SourceBroker.isRefused(""));
        assertFalse(SourceBroker.isRefused("yt-dlp: tempo esgotado"));
        assertFalse(SourceBroker.isRefused("sem conexão com a internet"));
    }

    @Test
    void apelidosDosPlanos() {
        assertEquals("standard", SourceBroker.slugOf(null));
        assertEquals("standard", SourceBroker.slugOf(AccessPlan.STANDARD));
        assertEquals("cookies", SourceBroker.slugOf(AccessPlan.cookies()));
        assertEquals("cli-web_safari", SourceBroker.slugOf(AccessPlan.client("web_safari")));
        assertEquals("cli-default_tv_samsung", SourceBroker.slugOf(AccessPlan.client("default,-tv_samsung")));
        assertEquals(SourceHealthStore.STANDARD, SourceBroker.slugOf(AccessPlan.STANDARD));
    }

    @Test
    void brokerEhUmStreamResolver() {
        StreamResolver r = new SourceBroker(new FakeResolver(), health());
        assertInstanceOf(StreamResolver.class, r);
        assertInstanceOf(ResolvedStream.class, r.resolve(video("v1")));
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ------------------------------------------------------------------ plano que resolveu x plano recusado

    @Test
    void recusaDoLinkMarcaOPlanoQueRealmenteResolveu() {
        FakeResolver fake = new FakeResolver();
        SourceBroker b = new SourceBroker(fake, health(), 5_000);
        String cli = SourceBroker.slugOf(AccessPlan.client("default,-tv_samsung"));
        // passo 0: o padrão resolve (veio do cache) e o servidor de vídeo recusa o link
        ResolvedStream s0 = b.resolve(video("vidREFCLI01"));
        assertTrue(s0.mediaUrl().endsWith("/standard"));
        assertEquals(AccessPlan.STANDARD, b.lastWonPlan("vidREFCLI01"));
        b.noteRefused(b.lastWonPlan("vidREFCLI01"));
        assertTrue(b.health().blocked("standard"));
        // passo 1: o cookies resolve o link e fica grudado — mas o servidor recusa o link dele
        ResolvedStream s1 = b.resolve(video("vidREFCLI01"));
        assertTrue(s1.mediaUrl().endsWith("/cookies"), s1.mediaUrl());
        assertEquals("cookies", b.health().sticky());
        assertEquals(AccessPlan.cookies(), b.lastWonPlan("vidREFCLI01"));
        assertEquals(0, b.ladder().indexOf(AccessPlan.cookies()), "o grudo pôs o cookies no passo 0 da escada");
        b.noteRefused(b.lastWonPlan("vidREFCLI01")); // marca o cookies, não o passo 1 da escada (que agora é o padrão)
        assertTrue(b.health().blocked("cookies"));
        assertEquals("", b.health().sticky(), "a recusa do plano grudado limpa o grudo");
        assertFalse(b.health().blocked(cli), "o cliente seguinte não foi recusado");
        // passo 2: agora resolve com outro cliente e o link toca
        fake.calls.clear();
        ResolvedStream s2 = b.resolve(video("vidREFCLI01"));
        assertEquals(cli, SourceBroker.slugOf(b.lastWonPlan("vidREFCLI01")));
        assertEquals(List.of(cli), fake.calls, "o cookies recusado não é tentado de novo");
        assertTrue(s2.mediaUrl().endsWith("/" + cli));
        assertNull(b.lastWonPlan("nunca-resolvido"));
        assertNull(b.lastWonPlan(null));
    }
}
