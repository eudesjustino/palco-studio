package br.com.palco.media;

import br.com.palco.core.AppSettings;
import br.com.palco.core.SettingsStore;
import br.com.palco.domain.Video;
import br.com.palco.playlist.QueueStore;
import br.com.palco.ytdlp.YouTubeLinks;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Testes de propriedade (estilo "property-based"): em vez de um exemplo por
 * teste, sorteia-se centenas de entradas com semente fixa e verifica-se uma
 * <b>invariante</b> que tem de valer para todas. Serve para achar casos de
 * canto que um teste de exemplo não pega (alturas estranhas, links colados
 * tortos, arquivos de fila/configuração corrompidos).
 */
class PropertyInvariantsTest {

    // ------------------------------------------------ escada de qualidade

    @Test
    void escadaDeQualidadeSempreDesceEAterminaEmZero() {
        Random rnd = new Random(1);
        List<Integer> alturas = new ArrayList<>(List.of(1, 2, 143, 144, 240, 359, 360, 361, 479, 480, 481, 719, 720, 721,
                1079, 1080, 1081, 1440, 2160, 4320, 100_000));
        for (int i = 0; i < 200; i++) {
            alturas.add(1 + rnd.nextInt(5000));
        }
        for (int h : alturas) {
            int atual = h;
            int passos = 0;
            int anterior = Integer.MAX_VALUE;
            while (atual > 0) {
                int proximo = PlaybackService.nextLowerHeight(atual);
                assertTrue(proximo == 0 || proximo == 360 || proximo == 480 || proximo == 720,
                        "degrau fora da escada para " + h + ": " + proximo);
                assertTrue(proximo < atual, "a escada tem de descer: " + atual + " -> " + proximo);
                assertTrue(proximo < anterior, "degraus repetidos para " + h);
                anterior = atual;
                atual = proximo;
                passos++;
                assertTrue(passos <= 5, "escada não termina em 0 para " + h);
            }
            assertEquals(0, atual);
            if (h <= 360) {
                assertEquals(0, PlaybackService.nextLowerHeight(h), "até 360 não há mais degrau");
            }
        }
        // A escada nominal do Palco.
        assertEquals(720, PlaybackService.nextLowerHeight(1080));
        assertEquals(480, PlaybackService.nextLowerHeight(720));
        assertEquals(360, PlaybackService.nextLowerHeight(480));
        assertEquals(0, PlaybackService.nextLowerHeight(360));
    }

    // ------------------------------------------------ seletor de formato alternativo

    @Test
    void seletorAlternativoSempreRespeitaATetoDeAlturaESintaxe() {
        Random rnd = new Random(2);
        for (int i = 0; i < 300; i++) {
            int h = i < 6 ? new int[]{144, 240, 360, 480, 720, 1080}[i] : 144 + rnd.nextInt(2000);
            for (boolean compat : new boolean[]{false, true}) {
                String sel = YtDlpStreamResolver.alternateSelector(h, compat);
                assertNotNull(sel);
                assertFalse(sel.isBlank());
                assertTrue(sel.contains("[height<=" + h + "]"), "teto de altura ausente: " + sel);
                assertFalse(sel.contains(" "), "seletor não pode ter espaço: " + sel);
                // Parênteses/colchetes equilibrados e sem "[]" vazio.
                int abre = 0;
                for (char c : sel.toCharArray()) {
                    if (c == '[') {
                        abre++;
                    } else if (c == ']') {
                        abre--;
                    }
                    assertTrue(abre >= 0, "fecha antes de abrir: " + sel);
                }
                assertEquals(0, abre, "colchetes desequilibrados: " + sel);
                assertFalse(sel.contains("[]"), "filtro vazio: " + sel);
                if (compat) {
                    assertTrue(sel.contains("vcodec!=avc1"), "modo compatível deve evitar avc1: " + sel);
                    // No modo compatível o último recurso é o formato progressivo (sem ffmpeg).
                    assertTrue(sel.endsWith("/b[height<=" + h + "][ext=mp4]"),
                            "falta o último recurso progressivo: " + sel);
                } else {
                    assertTrue(sel.contains("bv*[height<=" + h + "][ext=webm]+ba[ext=webm]"),
                            "primeiro caminho deve ser webm de melhor qualidade: " + sel);
                    assertTrue(sel.contains("/bv*[height<=" + h + "][ext=mp4]+ba[ext=m4a]"),
                            "falta o caminho mp4+m4a: " + sel);
                }
                // Todo "[height<=N]" presente respeita o teto pedido.
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("height<=(\\d+)").matcher(sel);
                while (m.find()) {
                    assertTrue(Integer.parseInt(m.group(1)) <= h, "altura acima do teto em " + sel);
                }
            }
        }
    }

    // ------------------------------------------------ links do YouTube

    @Test
    void extracaoDeLinkDoYouTubeNuncaQuebraESoDevolveIdValido() {
        Random rnd = new Random(3);
        String[] pedacos = {"https://www.youtube.com/watch?v=", "http://youtu.be/", "youtube.com/shorts/",
                "https://www.youtube.com/live/", "https://www.youtube.com/embed/", "https://youtube.com/watch?list=x&v=",
                " ", "\n", "\t", "?", "&", "=", "#", "%", "ção", "🎵", "a", "Z", "-", "_", "dQw4w9WgXcQ",
                "aaaaaaaaaaa", "bbbbbbbbbbb", "12345678901", "javascript:alert(1)", "file:///tmp/x.mp4"};
        String alfabeto = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-_ ?&=#/.:%çãé\n\t";
        for (int i = 0; i < 1500; i++) {
            StringBuilder sb = new StringBuilder();
            int partes = 1 + rnd.nextInt(5);
            for (int p = 0; p < partes; p++) {
                if (rnd.nextBoolean()) {
                    sb.append(pedacos[rnd.nextInt(pedacos.length)]);
                } else {
                    int n = rnd.nextInt(30);
                    for (int k = 0; k < n; k++) {
                        sb.append(alfabeto.charAt(rnd.nextInt(alfabeto.length())));
                    }
                }
            }
            String entrada = sb.toString();
            Optional<String> id = YouTubeLinks.extractVideoId(entrada);
            assertNotNull(id, "nunca pode devolver null: " + entrada);
            if (id.isPresent()) {
                String v = id.get();
                assertTrue(v.matches("[A-Za-z0-9_-]{11}"), "id inválido '" + v + "' para: " + entrada);
                assertTrue(entrada.contains(v), "o id tem de vir da própria entrada: " + entrada);
            }
        }
        assertTrue(YouTubeLinks.extractVideoId("dQw4w9WgXcQ").isPresent());
        assertTrue(YouTubeLinks.extractVideoId("https://youtu.be/dQw4w9WgXcQ?t=42").isPresent());
        assertFalse(YouTubeLinks.extractVideoId("https://vimeo.com/123456789").isPresent());
        assertFalse(YouTubeLinks.extractVideoId("").isPresent());
        assertFalse(YouTubeLinks.extractVideoId(null).isPresent());
    }

    // ------------------------------------------------ persistência sob arquivo corrompido

    @Test
    void filaSalvaCorrompidaOuEstranhaNuncaDerrubaOApp(@TempDir Path dir) throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        Random rnd = new Random(4);
        String lixo = "{}[]\",:nulltruefalse0123456789abc\n\t\\u0000çã";
        for (int i = 0; i < 60; i++) {
            Path file = dir.resolve("queue-" + i + ".json");
            StringBuilder sb = new StringBuilder();
            int n = rnd.nextInt(120);
            for (int k = 0; k < n; k++) {
                sb.append(lixo.charAt(rnd.nextInt(lixo.length())));
            }
            Files.writeString(file, sb.toString());
            try (QueueStore store = new QueueStore(file, mapper)) {
                List<Video> items = store.read();
                assertNotNull(items);
                assertTrue(items.isEmpty(), "lixo não pode virar item de fila");
            }
        }
        // JSON válido, mas com itens tortos: nulos, ids repetidos, campos ausentes,
        // arquivo local que não existe.
        Path file = dir.resolve("queue-torto.json");
        Files.writeString(file, """
                {"items":[
                  null,
                  {},
                  {"id":"   "},
                  {"id":"aaaaaaaaaaa"},
                  {"id":"aaaaaaaaaaa","title":"repetido"},
                  {"id":"bbbbbbbbbbb","title":null,"channel":null,"url":null,"localPath":null},
                  {"id":"local:sumiu","localPath":"/nao/existe/arquivo.mp4","title":"sumiu"},
                  {"id":"ccccccccccc","title":"ok","durationSeconds":-5,"viewCount":-1}
                ]}
                """);
        try (QueueStore store = new QueueStore(file, mapper)) {
            List<Video> items = store.read();
            Set<String> ids = new HashSet<>();
            for (Video v : items) {
                assertNotNull(v.id);
                assertFalse(v.id.isBlank(), "item sem id não pode passar");
                assertTrue(ids.add(v.id), "id repetido passou: " + v.id);
                assertNotNull(v.title);
                assertNotNull(v.channel);
                assertNotNull(v.label);
                assertNotNull(v.url);
                assertNotNull(v.thumbnailUrl);
                assertNotNull(v.localPath);
                assertFalse(v.isLocalFile(), "arquivo local inexistente tem de ser descartado");
            }
            assertEquals(List.of("aaaaaaaaaaa", "bbbbbbbbbbb", "ccccccccccc"),
                    items.stream().map(v -> v.id).toList());
        }
    }

    @Test
    void configuracoesCorrompidasOuEstranhasSempreVoltamValidadas(@TempDir Path dir) throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        Random rnd = new Random(5);
        String lixo = "{}[]\",:nulltruefalse0123456789-.eE\n\t\\ç";
        for (int i = 0; i < 60; i++) {
            Path file = dir.resolve("settings-" + i + ".json");
            StringBuilder sb = new StringBuilder();
            int n = rnd.nextInt(100);
            for (int k = 0; k < n; k++) {
                sb.append(lixo.charAt(rnd.nextInt(lixo.length())));
            }
            Files.writeString(file, sb.toString());
            SettingsStore store = new SettingsStore(file, mapper);
            AppSettings s = store.settings();
            assertNotNull(s, "configuração inválida tem de cair nos padrões");
            s.validate(); // não pode lançar exceção
        }
        // JSON válido com valores fora da faixa: o validate() tem de corrigir.
        Path file = dir.resolve("settings-fora.json");
        Files.writeString(file, """
                {"maxHeight":-99,"showVolume":500,"previewVolume":-10,"operatorScreen":-3,"showScreen":99,
                 "showBufferSeconds":-1,"thumbnailCacheDays":0,"downloadFolder":""}
                """);
        SettingsStore store = new SettingsStore(file, mapper);
        AppSettings s = store.settings();
        s.validate(); // não pode lançar exceção
        assertTrue(s.maxHeight >= 144 && s.maxHeight <= 4320, "maxHeight fora da faixa: " + s.maxHeight);
        assertTrue(s.showVolume >= 0 && s.showVolume <= 100, "showVolume fora da faixa: " + s.showVolume);
        assertTrue(s.previewVolume >= 0 && s.previewVolume <= 100, "previewVolume fora da faixa: " + s.previewVolume);
        assertTrue(s.operatorScreen >= 0, "tela do operador negativa: " + s.operatorScreen);
        assertTrue(s.showScreen >= 0, "tela do show negativa: " + s.showScreen);
    }
}
