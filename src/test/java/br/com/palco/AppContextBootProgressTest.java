package br.com.palco;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AppContextBootProgressTest {

    @TempDir
    Path tempDir;

    @AfterEach
    void limparPropriedades() {
        System.clearProperty("palco.dataDir");
        System.clearProperty("palco.home");
    }

    @Test
    void criacaoDosServicosAvisaCadaEtapaComFracaoCrescente() {
        System.setProperty("palco.dataDir", tempDir.resolve("dados").toString());
        System.setProperty("palco.home", tempDir.resolve("app").toString());
        List<String> mensagens = new CopyOnWriteArrayList<>();
        List<Double> fracoes = new CopyOnWriteArrayList<>();
        try (AppContext ctx = AppContext.create((fracao, mensagem) -> {
            fracoes.add(fracao);
            mensagens.add(mensagem);
        })) {
            assertNotNull(ctx.playback);
            assertNotNull(ctx.playlist);
        }
        assertEquals(mensagens.size(), fracoes.size());
        assertTrue(mensagens.size() >= 9, "esperava as etapas do boot, veio " + mensagens);
        for (int i = 0; i < fracoes.size(); i++) {
            assertTrue(fracoes.get(i) > 0 && fracoes.get(i) <= 1.0, "fração fora de 0..1: " + fracoes.get(i));
            assertFalse(mensagens.get(i).isBlank(), "mensagem vazia na etapa " + i);
        }
        // a barra nunca volta atrás
        for (int i = 1; i < fracoes.size(); i++) {
            assertTrue(fracoes.get(i) >= fracoes.get(i - 1), "a fração voltou atrás na etapa " + i + ": " + fracoes);
        }
        // termina em "Serviços prontos" a 30% (o restante é a interface, no PalcoApp)
        assertEquals(0.30, fracoes.get(fracoes.size() - 1), 1e-9);
        assertEquals("Serviços prontos", mensagens.get(mensagens.size() - 1));
        // as etapas esperadas aparecem, nesta ordem
        List<String> esperadas = List.of("Criando as pastas", "Lendo as configurações", "Preparando a busca",
                "Carregando os downloads", "Restaurando a fila", "Preparando o player", "Preparando as miniaturas",
                "Preparando a API do plugin");
        int pos = 0;
        for (String esperada : esperadas) {
            int achou = -1;
            for (int i = pos; i < mensagens.size(); i++) {
                if (mensagens.get(i).startsWith(esperada)) {
                    achou = i;
                    break;
                }
            }
            assertTrue(achou >= 0, "faltou a etapa \"" + esperada + "\" na ordem certa: " + mensagens);
            pos = achou + 1;
        }
    }

    @Test
    void criacaoSemSplashNaoFalha() {
        System.setProperty("palco.dataDir", tempDir.resolve("dados2").toString());
        System.setProperty("palco.home", tempDir.resolve("app2").toString());
        try (AppContext ctx = AppContext.create()) {
            assertNotNull(ctx.settings());
        }
        try (AppContext ctx = AppContext.create(null)) {
            assertNotNull(ctx.settings());
        }
    }
}
