package br.com.palco.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Exportação do diagnóstico (Fase E): ZIP com resumo, eventos e log, nome
 * único, leitura do fim dos arquivos e configurações sem cookies.
 */
class DiagnosticExporterTest {

    @TempDir
    Path tmp;

    private static Map<String, String> unzip(Path zip) throws IOException {
        Map<String, String> entries = new HashMap<>();
        try (ZipInputStream in = new ZipInputStream(Files.newInputStream(zip))) {
            ZipEntry entry;
            while ((entry = in.getNextEntry()) != null) {
                entries.put(entry.getName(), new String(in.readAllBytes(), StandardCharsets.UTF_8));
                in.closeEntry();
            }
        }
        return entries;
    }

    @Test
    void exportGeraZipComResumoEventosELog() throws IOException {
        Path log = tmp.resolve("palco.log");
        Path events = tmp.resolve("eventos.jsonl");
        Files.writeString(log, "2026-12-27 20:00:00.000 [play] linha do log\n", StandardCharsets.UTF_8);
        Files.writeString(events, "{\"area\":\"sessao\",\"evento\":\"aberta\"}\n", StandardCharsets.UTF_8);
        Path dir = tmp.resolve("diagnosticos");
        LocalDateTime now = LocalDateTime.of(2026, 12, 27, 20, 30, 5);

        Path zip = DiagnosticExporter.export(dir, List.of("Palco Studio 1.0.0 — diagnóstico", "linha 2"), log, events, now);

        assertEquals(dir.resolve("palco-diagnostico-20261227-203005.zip"), zip);
        assertTrue(Files.isRegularFile(zip));
        Map<String, String> entries = unzip(zip);
        assertEquals(3, entries.size(), entries.keySet().toString());
        assertTrue(entries.get("resumo.txt").contains("Palco Studio 1.0.0 — diagnóstico"));
        assertTrue(entries.get("resumo.txt").contains("linha 2"));
        assertTrue(entries.get("eventos.jsonl").contains("\"evento\":\"aberta\""));
        assertTrue(entries.get("palco.log").contains("linha do log"));
    }

    @Test
    void exportSemLogsAindaGeraOZipComEntradasVazias() throws IOException {
        Path zip = DiagnosticExporter.export(tmp.resolve("d"), List.of("resumo"), tmp.resolve("nao-existe.log"),
                tmp.resolve("nao-existe.jsonl"), LocalDateTime.of(2026, 1, 2, 3, 4, 5));
        Map<String, String> entries = unzip(zip);
        assertEquals(3, entries.size());
        assertEquals("", entries.get("palco.log"));
        assertEquals("", entries.get("eventos.jsonl"));
        assertEquals("resumo" + System.lineSeparator(), entries.get("resumo.txt"));
    }

    @Test
    void exportSemResumoNaoQuebra() throws IOException {
        Path zip = DiagnosticExporter.export(tmp, null, null, null, LocalDateTime.of(2026, 1, 2, 3, 4, 5));
        assertEquals(System.lineSeparator(), unzip(zip).get("resumo.txt"));
    }

    @Test
    void exportSemPastaDeDestinoFalha() {
        assertThrows(IOException.class, () -> DiagnosticExporter.export(null, List.of("x"), null, null, null));
    }

    @Test
    void exportEmPastaInvalidaFalha() throws IOException {
        // O destino é um arquivo comum, não uma pasta: não há onde criar o ZIP.
        Path notADir = tmp.resolve("arquivo.txt");
        Files.writeString(notADir, "não sou uma pasta", StandardCharsets.UTF_8);
        assertThrows(IOException.class, () -> DiagnosticExporter.export(notADir, List.of("x"), null, null,
                LocalDateTime.of(2026, 5, 6, 7, 8, 9)));
        assertEquals("não sou uma pasta", Files.readString(notADir, StandardCharsets.UTF_8), "o arquivo não foi tocado");
    }

    @Test
    void nomeUnicoAcrescentaSufixoQuandoRepete() throws IOException {
        Path dir = tmp.resolve("nomes");
        Files.createDirectories(dir);
        LocalDateTime now = LocalDateTime.of(2026, 12, 27, 20, 30, 5);
        Path first = DiagnosticExporter.uniqueFile(dir, now);
        assertEquals("palco-diagnostico-20261227-203005.zip", first.getFileName().toString());
        Files.createFile(first);
        Path second = DiagnosticExporter.uniqueFile(dir, now);
        assertEquals("palco-diagnostico-20261227-203005-2.zip", second.getFileName().toString());
        Files.createFile(second);
        assertEquals("palco-diagnostico-20261227-203005-3.zip",
                DiagnosticExporter.uniqueFile(dir, now).getFileName().toString());
        // Dois exports no mesmo segundo não se sobrescrevem.
        Path a = DiagnosticExporter.export(dir, List.of("a"), null, null, now);
        Path b = DiagnosticExporter.export(dir, List.of("b"), null, null, now);
        assertFalse(a.equals(b));
        assertTrue(unzip(b).get("resumo.txt").contains("b"));
        assertTrue(unzip(a).get("resumo.txt").contains("a"));
    }

    @Test
    void tailLeSoAsUltimasLinhas() throws IOException {
        Path f = tmp.resolve("linhas.txt");
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= 10; i++) {
            sb.append("linha ").append(i).append('\n');
        }
        Files.writeString(f, sb.toString(), StandardCharsets.UTF_8);
        assertEquals("linha 8\nlinha 9\nlinha 10\n", DiagnosticExporter.tail(f, 3, 1024 * 1024));
        assertEquals("linha 1\nlinha 2\nlinha 3\nlinha 4\nlinha 5\nlinha 6\nlinha 7\nlinha 8\nlinha 9\nlinha 10\n",
                DiagnosticExporter.tail(f, 50, 1024 * 1024));
        assertEquals("", DiagnosticExporter.tail(f, 3, 0), "teto de 1 byte: só sobra o fim de linha");
    }

    @Test
    void tailRespeitaOTetoDeBytesEDescartaALinhaCortada() throws IOException {
        Path f = tmp.resolve("grande.txt");
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= 100; i++) {
            sb.append("linha ").append(String.format("%03d", i)).append(" ....................\n");
        }
        Files.writeString(f, sb.toString(), StandardCharsets.UTF_8);
        String tail = DiagnosticExporter.tail(f, 1000, 100);
        assertTrue(tail.length() > 0);
        assertTrue(tail.getBytes(StandardCharsets.UTF_8).length <= 100, "não passa do teto de bytes");
        assertFalse(tail.contains("linha 001"), "o começo do arquivo fica de fora");
        String[] lines = tail.split("\n");
        assertTrue(lines[lines.length - 1].startsWith("linha 100"), lines[lines.length - 1]);
        for (String line : lines) {
            assertTrue(line.startsWith("linha ") && line.endsWith("...................."), "linha inteira: " + line);
        }
    }

    @Test
    void tailDeArquivoAusenteOuNuloEhVazio() {
        assertEquals("", DiagnosticExporter.tail(tmp.resolve("sumiu.log"), 10, 1024));
        assertEquals("", DiagnosticExporter.tail(null, 10, 1024));
        assertEquals("", DiagnosticExporter.tail(tmp, 10, 1024), "pasta não é arquivo");
    }

    @Test
    void ambienteTrazVersaoJavaSistemaEMotor() {
        List<String> lines = DiagnosticExporter.environment("libmpv 0.37.0", "yt-dlp 2026.12.12", "ffmpeg 7.1", "QuickJS 2025");
        String text = String.join("\n", lines);
        assertTrue(text.contains(AppInfo.NAME + " " + AppInfo.VERSION + " — diagnóstico"), text);
        assertTrue(text.contains("Java: " + System.getProperty("java.version")), text);
        assertTrue(text.contains("Sistema: "), text);
        assertTrue(text.contains("Motor de vídeo: libmpv 0.37.0"), text);
        assertTrue(text.contains("yt-dlp: yt-dlp 2026.12.12"), text);
        assertTrue(text.contains("ffmpeg: ffmpeg 7.1"), text);
        assertTrue(text.contains("QuickJS: QuickJS 2025"), text);
        assertEquals("Palco Studio 1.0.0", AppInfo.NAME + " " + AppInfo.VERSION);
    }

    @Test
    void ambienteAceitaValoresAusentes() {
        String text = String.join("\n", DiagnosticExporter.environment(null, " ", null, ""));
        assertTrue(text.contains("Motor de vídeo: (não informado)"), text);
        assertTrue(text.contains("yt-dlp: (não informado)"), text);
    }

    @Test
    void configuracoesNaoTrazemCookiesNemCredenciais() {
        AppSettings s = new AppSettings();
        s.operatorScreen = 0;
        s.showScreen = 1;
        s.showVolume = 80;
        s.previewVolume = 70;
        s.maxHeight = 1080;
        s.videoEngine = "mpv";
        s.pluginEnabled = true;
        s.pluginPort = 47810;
        List<String> lines = DiagnosticExporter.settings(s);
        String text = String.join("\n", lines);
        assertEquals("Configurações (sem cookies nem credenciais):", lines.get(0));
        assertTrue(text.contains("telas: operador=0, show=1"), text);
        assertTrue(text.contains("volume: show=80%, "), text);
        assertTrue(text.contains("prévia=70%"), text);
        assertTrue(text.contains("vídeo: altura máxima=1080p, motor=mpv"), text);
        assertTrue(text.contains("plugin: ativo=true, porta=47810"), text);
        // Fora o título (que avisa que não há cookies), nenhuma linha pode citar credenciais.
        String body = String.join("\n", lines.subList(1, lines.size())).toLowerCase(java.util.Locale.ROOT);
        for (String forbidden : new String[]{"cookie", "senha", "password", "token", "secret", "navegador"}) {
            assertFalse(body.contains(forbidden), "não pode citar " + forbidden + ":\n" + text);
        }
    }

    @Test
    void configuracoesNulasDevolvemListaVazia() {
        assertTrue(DiagnosticExporter.settings(null).isEmpty());
    }

    @Test
    void exportComMuitasLinhasCortaPelosTetos() throws IOException {
        Path events = tmp.resolve("eventos.jsonl");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 900; i++) {
            sb.append("{\"n\":").append(i).append("}\n");
        }
        Files.writeString(events, sb.toString(), StandardCharsets.UTF_8);
        Path zip = DiagnosticExporter.export(tmp.resolve("muitos"), List.of("r"), null, events,
                LocalDateTime.of(2026, 12, 27, 21, 0, 0));
        String exported = unzip(zip).get("eventos.jsonl");
        String[] lines = exported.split("\n");
        assertEquals(DiagnosticExporter.EVENTS_TAIL_LINES, lines.length);
        assertEquals("{\"n\":400}", lines[0], "começa na linha 900-500");
        assertEquals("{\"n\":899}", lines[lines.length - 1]);
        assertNotNull(exported);
    }
}
