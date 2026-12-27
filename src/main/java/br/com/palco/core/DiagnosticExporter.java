package br.com.palco.core;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Exportação do diagnóstico (Fase E): um arquivo ZIP com
 * <ul>
 *   <li>{@code resumo.txt} — versão do app, sistema, Java, motor de vídeo,
 *       binários, configurações (sem cookies), fila, cache, fontes, sessões de
 *       mídia e as últimas linhas de cada histórico de sessão;</li>
 *   <li>{@code eventos.jsonl} — as últimas linhas do log estruturado;</li>
 *   <li>{@code palco.log} — as últimas linhas do log de texto.</li>
 * </ul>
 *
 * <p>Serve para o operador mandar um único arquivo quando algo dá errado. Nada
 * de segredo vai junto: as configurações exportadas não incluem cookies nem
 * credenciais (ver {@link #settings(AppSettings)}). Classe sem JavaFX: testada
 * com arquivos temporários.</p>
 */
public final class DiagnosticExporter {

    /** Prefixo do arquivo gerado ({@code palco-diagnostico-AAAAMMDD-HHmmss.zip}). */
    public static final String PREFIX = "palco-diagnostico-";
    /** Quantas linhas do log estruturado entram no ZIP. */
    public static final int EVENTS_TAIL_LINES = 500;
    /** Quantas linhas do log de texto entram no ZIP. */
    public static final int LOG_TAIL_LINES = 3_000;
    /** Teto de bytes lidos de cada log (o fim do arquivo é o que interessa). */
    public static final long TAIL_MAX_BYTES = 512 * 1024;

    private static final DateTimeFormatter NAME_TS = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    private DiagnosticExporter() {
    }

    /**
     * Gera o ZIP do diagnóstico na pasta {@code dir} e devolve o caminho criado.
     *
     * @param dir        pasta de destino (criada se não existir)
     * @param summary    linhas do resumo (texto puro, uma por linha)
     * @param logFile    {@code palco.log} (pode não existir)
     * @param eventsFile {@code eventos.jsonl} (pode não existir)
     * @param now        instante para o nome do arquivo (null = agora)
     */
    public static Path export(Path dir, List<String> summary, Path logFile, Path eventsFile, LocalDateTime now)
            throws IOException {
        if (dir == null) {
            throw new IOException("Pasta de destino do diagnóstico não informada.");
        }
        Files.createDirectories(dir);
        Path zip = uniqueFile(dir, now == null ? LocalDateTime.now() : now);
        String resumo = (summary == null ? "" : String.join(System.lineSeparator(), summary)) + System.lineSeparator();
        try (OutputStream out = Files.newOutputStream(zip); ZipOutputStream z = new ZipOutputStream(out)) {
            put(z, "resumo.txt", resumo);
            put(z, "eventos.jsonl", tail(eventsFile, EVENTS_TAIL_LINES, TAIL_MAX_BYTES));
            put(z, "palco.log", tail(logFile, LOG_TAIL_LINES, TAIL_MAX_BYTES));
        } catch (IOException | RuntimeException e) {
            try {
                Files.deleteIfExists(zip);
            } catch (IOException ignored) {
            }
            if (e instanceof IOException io) {
                throw io;
            }
            throw new IOException("Falha ao gerar o diagnóstico: " + e.getMessage(), e);
        }
        return zip;
    }

    /** Nome único dentro de {@code dir}: {@code palco-diagnostico-AAAAMMDD-HHmmss.zip}, com -2, -3… se repetir. */
    public static Path uniqueFile(Path dir, LocalDateTime now) {
        String base = PREFIX + now.format(NAME_TS);
        Path candidate = dir.resolve(base + ".zip");
        int n = 2;
        while (Files.exists(candidate)) {
            candidate = dir.resolve(base + "-" + n + ".zip");
            n++;
        }
        return candidate;
    }

    /**
     * Últimas {@code maxLines} linhas de um arquivo, lendo no máximo
     * {@code maxBytes} do fim. Arquivo ausente ou ilegível devolve texto vazio
     * (o diagnóstico sai mesmo que um dos logs não exista).
     */
    public static String tail(Path file, int maxLines, long maxBytes) {
        if (file == null) {
            return "";
        }
        try {
            if (!Files.isRegularFile(file)) {
                return "";
            }
            byte[] data;
            try (SeekableByteChannel ch = Files.newByteChannel(file)) {
                long size = ch.size();
                long start = Math.max(0, size - Math.max(1, maxBytes));
                ch.position(start);
                ByteBuffer buf = ByteBuffer.allocate((int) (size - start));
                while (buf.hasRemaining()) {
                    int read = ch.read(buf);
                    if (read <= 0) {
                        break;
                    }
                }
                data = Arrays.copyOf(buf.array(), buf.position());
                if (start > 0) {
                    int nl = 0;
                    while (nl < data.length && data[nl] != '\n') {
                        nl++;
                    }
                    data = nl < data.length ? Arrays.copyOfRange(data, nl + 1, data.length) : new byte[0];
                }
            }
            String text = new String(data, StandardCharsets.UTF_8);
            if (maxLines <= 0) {
                return text;
            }
            String[] lines = text.split("\r?\n", -1);
            int end = lines.length;
            if (end > 0 && lines[end - 1].isEmpty()) {
                end--;
            }
            int from = Math.max(0, end - maxLines);
            StringBuilder sb = new StringBuilder();
            for (int i = from; i < end; i++) {
                sb.append(lines[i]).append('\n');
            }
            return sb.toString();
        } catch (IOException | RuntimeException e) {
            return "";
        }
    }

    /** Linhas de ambiente para o resumo (app, sistema, Java, motor e binários). */
    public static List<String> environment(String engine, String ytDlp, String ffmpeg, String quickJs) {
        List<String> lines = new ArrayList<>();
        lines.add(AppInfo.NAME + " " + AppInfo.VERSION + " — diagnóstico");
        lines.add("Sistema: " + System.getProperty("os.name", "?") + " " + System.getProperty("os.version", "")
                + " (" + System.getProperty("os.arch", "?") + ") · "
                + Runtime.getRuntime().availableProcessors() + " processadores · memória máxima "
                + (Runtime.getRuntime().maxMemory() / (1024 * 1024)) + " MB");
        lines.add("Java: " + System.getProperty("java.version", "?") + " (" + System.getProperty("java.vendor", "?")
                + ") em " + System.getProperty("java.home", "?"));
        lines.add("Idioma: " + Locale.getDefault().toLanguageTag() + " · fuso " + TimeZone.getDefault().getID());
        lines.add("Motor de vídeo: " + safe(engine));
        lines.add("yt-dlp: " + safe(ytDlp));
        lines.add("ffmpeg: " + safe(ffmpeg));
        lines.add("QuickJS: " + safe(quickJs));
        return lines;
    }

    /**
     * Linhas das configurações do app para o resumo. Não inclui cookies,
     * navegador de cookies nem caminhos de credenciais: o diagnóstico pode ser
     * compartilhado sem expor a conta do operador.
     */
    public static List<String> settings(AppSettings s) {
        List<String> lines = new ArrayList<>();
        if (s == null) {
            return lines;
        }
        lines.add("Configurações (sem cookies nem credenciais):");
        lines.add("  telas: operador=" + s.operatorScreen + ", show=" + s.showScreen
                + ", operador maximizado=" + s.operatorMaximized);
        lines.add("  show: sempre na frente=" + s.showAlwaysOnTop + ", fechar no fim da fila=" + s.showCloseAtQueueEnd
                + ", esconder cursor=" + s.showHideCursor + ", quadro a quadro=" + s.showMirrorFrameExact
                + ", avançar automaticamente=" + s.autoAdvance);
        lines.add("  volume: show=" + s.showVolume + "%, mudo=" + s.showMuted + ", prévia=" + s.previewVolume + "%");
        lines.add("  vídeo: altura máxima=" + s.maxHeight + "p, motor=" + s.videoEngine
                + ", fade no fim=" + s.fadeOutMs + " ms, fade ao encerrar=" + s.showStopFadeMs + " ms");
        lines.add("  cache: teto=" + s.cacheMaxMb + " MB, pré-carga=" + s.cachePrefetchSeconds
                + " s, modo culto=" + s.cultoMode);
        lines.add("  busca: limite=" + s.searchLimit + " resultados por página");
        lines.add("  plugin: ativo=" + s.pluginEnabled + ", porta=" + s.pluginPort);
        return lines;
    }

    private static void put(ZipOutputStream z, String name, String text) throws IOException {
        z.putNextEntry(new ZipEntry(name));
        z.write(text.getBytes(StandardCharsets.UTF_8));
        z.closeEntry();
    }

    private static String safe(String value) {
        return value == null || value.isBlank() ? "(não informado)" : value;
    }
}
