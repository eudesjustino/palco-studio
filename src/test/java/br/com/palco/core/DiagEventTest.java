package br.com.palco.core;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Log estruturado (Fase E): linha JSON de cada evento em {@code eventos.jsonl},
 * a mesma informação legível em {@code palco.log}, escapes corretos e rotação.
 */
class DiagEventTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir
    Path tmp;

    private Path previousLog;
    private Path previousEvents;

    @BeforeEach
    void remember() {
        previousLog = Diag.file();
        previousEvents = Diag.eventsFile();
    }

    @AfterEach
    void restore() {
        if (previousLog != null && previousLog.getParent() != null) {
            Diag.init(previousLog.getParent());
        } else {
            Diag.reset();
        }
    }

    private static JsonNode parse(String line) throws IOException {
        return JSON.readTree(line);
    }

    @Test
    void jsonLineTemTsAreaEventoECamposNaOrdem() throws IOException {
        String line = Diag.jsonLine("sessao", "mudou", "sessao", "s1", "de", "RESOLVING", "para", "OPENING",
                "ms", 435L);
        assertTrue(line.startsWith("{\"ts\":\""), line);
        assertTrue(line.endsWith("}"), line);
        assertTrue(line.contains("\"ts\":\"20"), line);
        int ts = line.indexOf("\"ts\":");
        int area = line.indexOf("\"area\":\"sessao\"");
        int evento = line.indexOf("\"evento\":\"mudou\"");
        int sessao = line.indexOf("\"sessao\":\"s1\"");
        int ms = line.indexOf("\"ms\":435");
        assertTrue(ts < area && area < evento && evento < sessao && sessao < ms, "ordem dos campos: " + line);
        JsonNode node = parse(line);
        assertEquals("sessao", node.get("area").asText());
        assertEquals("mudou", node.get("evento").asText());
        assertEquals("s1", node.get("sessao").asText());
        assertEquals("RESOLVING", node.get("de").asText());
        assertEquals("OPENING", node.get("para").asText());
        assertEquals(435L, node.get("ms").asLong());
        assertTrue(node.get("ts").asText().matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}"),
                node.get("ts").asText());
        assertFalse(line.contains("\n"), "uma linha só, sem quebra");
    }

    @Test
    void jsonLineEscapaTextoEDistingueTipos() throws IOException {
        String line = Diag.jsonLine("play", "recado", "texto", "disse \"oi\"\\ e\nquebrou\tlinha", "inteiro", 7,
                "longo", 9_000_000_000L, "sim", true, "nada", null, "decimal", 1.5, "nan", Double.NaN,
                "infinito", Double.POSITIVE_INFINITY);
        JsonNode node = parse(line);
        assertEquals("disse \"oi\"\\ e\nquebrou\tlinha", node.get("texto").asText());
        assertTrue(node.get("inteiro").isInt());
        assertEquals(7, node.get("inteiro").asInt());
        assertTrue(node.get("longo").isLong());
        assertEquals(9_000_000_000L, node.get("longo").asLong());
        assertTrue(node.get("sim").isBoolean());
        assertTrue(node.get("sim").asBoolean());
        assertTrue(node.get("nada").isNull());
        assertTrue(node.get("decimal").isDouble());
        assertEquals(1.5, node.get("decimal").asDouble());
        assertTrue(node.get("nan").isNull(), "NaN não existe em JSON: vira null");
        assertTrue(node.get("infinito").isNull(), "infinito também vira null");
        assertFalse(line.contains("\n") || line.contains("\t"), "quebras e tabulações ficam escapadas: " + line);
    }

    @Test
    void jsonLineAceitaAreaEventoNulosEParesIncompletos() throws IOException {
        JsonNode node = parse(Diag.jsonLine(null, null, "a", 1, "b"));
        assertEquals("", node.get("area").asText());
        assertEquals("", node.get("evento").asText());
        assertEquals(1, node.get("a").asInt());
        assertFalse(node.has("b"), "par sem valor é ignorado");
        String bare = Diag.jsonLine("x", "y");
        assertTrue(bare.matches("\\{\"ts\":\"\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}\",\"area\":\"x\",\"evento\":\"y\"}"),
                bare);
        assertTrue(Diag.jsonLine("x", "y", (Object[]) null).endsWith("\"evento\":\"y\"}"));
    }

    @Test
    void quoteEscapaAspasBarraControlesEHex() {
        assertEquals("\"simples\"", Diag.quote("simples"));
        assertEquals("\"a\\\"b\"", Diag.quote("a\"b"));
        assertEquals("\"a\\\\b\"", Diag.quote("a\\b"));
        assertEquals("\"a\\nb\\rc\\td\"", Diag.quote("a\nb\rc\td"));
        assertEquals("\"\\u0001\\u001f\"", Diag.quote("\u0001\u001f"));
        assertEquals("null", Diag.quote(null));
        assertEquals("\"acentuação çãé\"", Diag.quote("acentuação çãé"), "UTF-8 não é escapado");
    }

    @Test
    void legivelColocaAspasQuandoTemEspacoOuIgual() {
        assertEquals("sessao=s1 de=RESOLVING ms=12", Diag.readable("sessao", "s1", "de", "RESOLVING", "ms", 12));
        assertEquals("motivo=\"player aberto\"", Diag.readable("motivo", "player aberto"));
        assertEquals("motivo=\"a=b\"", Diag.readable("motivo", "a=b"));
        assertEquals("vazio=\"\"", Diag.readable("vazio", ""));
        assertEquals("nulo=\"\"", Diag.readable("nulo", null));
        assertEquals("texto=\"disse 'oi'\"", Diag.readable("texto", "disse \"oi\""), "aspas viram apóstrofo no texto legível");
        assertEquals("a=1", Diag.readable("a", 1, "b"));
        assertEquals("", Diag.readable((Object[]) null));
    }

    @Test
    void eventGravaNosDoisArquivos() throws IOException {
        Diag.init(tmp.resolve("logs"));
        Diag.event("sessao", "aberta", "sessao", "s1", "tela", "prévia", "video", "vidNORMAL01", "titulo", "Vídeo de teste");
        Diag.event("sessao", "mudou", "sessao", "s1", "de", "RESOLVING", "para", "OPENING", "motivo", "player aberto", "ms", 120);

        Path events = Diag.eventsFile();
        assertNotNull(events);
        assertEquals(tmp.resolve("logs").resolve("eventos.jsonl"), events);
        assertEquals(tmp.resolve("logs").resolve("palco.log"), Diag.file());
        List<String> lines = Files.readAllLines(events, StandardCharsets.UTF_8);
        assertEquals(2, lines.size());
        JsonNode first = parse(lines.get(0));
        assertEquals("sessao", first.get("area").asText());
        assertEquals("aberta", first.get("evento").asText());
        assertEquals("s1", first.get("sessao").asText());
        assertEquals("prévia", first.get("tela").asText());
        assertEquals("Vídeo de teste", first.get("titulo").asText());
        JsonNode second = parse(lines.get(1));
        assertEquals("mudou", second.get("evento").asText());
        assertEquals("OPENING", second.get("para").asText());
        assertEquals("player aberto", second.get("motivo").asText());
        assertEquals(120, second.get("ms").asInt());

        String log = Files.readString(Diag.file(), StandardCharsets.UTF_8);
        assertTrue(log.contains("[sessao] aberta sessao=s1 tela=prévia video=vidNORMAL01 titulo=\"Vídeo de teste\""), log);
        assertTrue(log.contains("[sessao] mudou sessao=s1 de=RESOLVING para=OPENING motivo=\"player aberto\" ms=120"), log);
        assertEquals(2, log.lines().count());
    }

    @Test
    void eventSemInitNaoQuebra() {
        Diag.reset();
        assertDoesNotThrow(() -> Diag.event("x", "y", "a", 1));
        assertDoesNotThrow(() -> Diag.log("x", "texto"));
        assertEquals(null, Diag.file());
        assertEquals(null, Diag.eventsFile());
    }

    @Test
    void eventosGiramEmUmMegabyteEMeio() throws IOException {
        Diag.init(tmp.resolve("giro"));
        Path events = Diag.eventsFile();
        // Um arquivo acima do teto (1,5 MB) gira para eventos.jsonl.1 antes da próxima linha.
        Files.writeString(events, "x".repeat(1_600_000) + "\n", StandardCharsets.UTF_8);
        Diag.event("sessao", "nova", "sessao", "s9");
        Path rotated = events.resolveSibling("eventos.jsonl.1");
        assertTrue(Files.isRegularFile(rotated), "o arquivo antigo foi para eventos.jsonl.1");
        assertEquals(1_600_001L, Files.size(rotated));
        List<String> lines = Files.readAllLines(events, StandardCharsets.UTF_8);
        assertEquals(1, lines.size());
        assertEquals("s9", parse(lines.get(0)).get("sessao").asText());

        // O log de texto gira do mesmo jeito.
        Path log = Diag.file();
        Files.writeString(log, "y".repeat(1_600_000) + "\n", StandardCharsets.UTF_8);
        Diag.log("play", "depois do giro");
        assertTrue(Files.isRegularFile(log.resolveSibling("palco.log.1")));
        assertTrue(Files.readString(log, StandardCharsets.UTF_8).contains("[play] depois do giro"));
    }

    @Test
    void initCriaAPastaDeLogs() {
        Path dir = tmp.resolve("a").resolve("b").resolve("logs");
        assertFalse(Files.exists(dir));
        Diag.init(dir);
        assertTrue(Files.isDirectory(dir));
        assertEquals(dir.resolve("eventos.jsonl"), Diag.eventsFile());
        assertDoesNotThrow(() -> Diag.init(null), "init(null) não muda nada");
        assertEquals(dir.resolve("eventos.jsonl"), Diag.eventsFile());
    }

    @Test
    void shortUrlEscondeOsParametros() {
        assertEquals("rr1.googlevideo.com/videoplayback", Diag.shortUrl("https://rr1.googlevideo.com/videoplayback?expire=1&sig=abc"));
        assertEquals("", Diag.shortUrl(null));
    }
}
