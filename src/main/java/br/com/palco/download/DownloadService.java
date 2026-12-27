package br.com.palco.download;

import br.com.palco.core.AppPaths;
import br.com.palco.core.AppSettings;
import br.com.palco.domain.DownloadProgress;
import br.com.palco.domain.DownloadRecord;
import br.com.palco.domain.Video;
import br.com.palco.ytdlp.YtDlp;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * Baixa vídeos do YouTube com yt-dlp, reportando progresso e permitindo cancelar.
 * O arquivo final é registrado no DownloadStore para reprodução local automática.
 */
public final class DownloadService {
    /**
     * Marca no início de cada linha de progresso. O yt-dlp não imprime o prefixo
     * "download:" do template (ele é só o tipo do template), por isso o marcador
     * vai dentro do próprio texto.
     */
    static final String PROGRESS_PREFIX = "PALCO|";

    private final YtDlp ytDlp;
    private final DownloadStore store;
    private final AppPaths paths;
    private final java.util.function.Supplier<AppSettings> settings;
    private final Map<String, DownloadTask> active = new ConcurrentHashMap<>();
    private final CopyOnWriteArrayList<Consumer<DownloadProgress>> stateListeners = new CopyOnWriteArrayList<>();

    public DownloadService(YtDlp ytDlp, DownloadStore store, AppPaths paths,
                           java.util.function.Supplier<AppSettings> settings) {
        this.ytDlp = ytDlp;
        this.store = store;
        this.paths = paths;
        this.settings = settings;
    }

    public DownloadHandle download(Video video, Consumer<DownloadProgress> listener) {
        DownloadTask task;
        synchronized (active) {
            DownloadTask existing = active.get(video.id);
            if (existing != null && !existing.isDone()) {
                task = existing;
            } else {
                task = new DownloadTask(video);
                active.put(video.id, task);
                task.start();
            }
        }
        if (listener != null) {
            task.addListener(listener);
        }
        notifyState(progressOf(video.id));
        return task;
    }

    public boolean isDownloading(String videoId) {
        DownloadTask task = active.get(videoId);
        return task != null && !task.isDone();
    }

    /** Último progresso conhecido de um download em andamento (ou null se não houver). */
    public DownloadProgress progressOf(String videoId) {
        DownloadTask task = active.get(videoId);
        if (task == null || task.isDone()) {
            return null;
        }
        DownloadProgress current = task.lastProgress;
        return current != null ? current : DownloadProgress.preparing(videoId);
    }

    /** Cancela o download de um vídeo, se estiver em andamento. */
    public void cancel(String videoId) {
        DownloadTask task = active.get(videoId);
        if (task != null) {
            task.cancel();
        }
    }

    /**
     * Avisa sempre que um download começa, avança ou termina (para a tela da Fila).
     * Recebe o progresso emitido (inclusive DONE/ERROR/CANCELLED) ou null quando
     * a tarefa é encerrada.
     */
    public void addStateListener(Consumer<DownloadProgress> listener) {
        if (listener != null) {
            stateListeners.add(listener);
        }
    }

    public void removeStateListener(Consumer<DownloadProgress> listener) {
        stateListeners.remove(listener);
    }

    private void notifyState(DownloadProgress progress) {
        for (Consumer<DownloadProgress> listener : stateListeners) {
            try {
                listener.accept(progress);
            } catch (RuntimeException ignored) {
            }
        }
    }

    private final class DownloadTask implements DownloadHandle {
        private final Video video;
        private final CopyOnWriteArrayList<Consumer<DownloadProgress>> listeners = new CopyOnWriteArrayList<>();
        private volatile Process process;
        private volatile boolean cancelled;
        private volatile boolean done;
        private volatile DownloadProgress lastProgress;
        /** 1 = primeiro arquivo (vídeo ou único); 2 = segundo arquivo (áudio) antes de juntar. */
        private int pass = 1;
        private double maxSeen;

        private DownloadTask(Video video) {
            this.video = video;
        }

        private void start() {
            Thread.ofVirtual().name("palco-download-" + video.id).start(this::run);
        }

        @Override
        public String videoId() {
            return video.id;
        }

        @Override
        public void addListener(Consumer<DownloadProgress> listener) {
            if (listener == null) {
                return;
            }
            listeners.add(listener);
            DownloadProgress current = lastProgress;
            if (current != null) {
                listener.accept(current);
            }
        }

        @Override
        public void cancel() {
            cancelled = true;
            Process p = process;
            if (p != null) {
                p.destroy();
            }
        }

        @Override
        public boolean isDone() {
            return done;
        }

        private void emit(DownloadProgress progress) {
            lastProgress = progress;
            for (Consumer<DownloadProgress> listener : listeners) {
                try {
                    listener.accept(progress);
                } catch (RuntimeException ignored) {
                }
            }
            notifyState(progress);
        }

        private record Exec(int exit, String tail) {
        }

        /** Executa o yt-dlp com os argumentos montados + autenticação + URL e acompanha o progresso. */
        private Exec execute(List<String> baseArgs, List<String> auth) throws IOException, InterruptedException {
            List<String> command = new ArrayList<>(ytDlp.commandPrefix());
            command.addAll(baseArgs);
            command.addAll(auth);
            command.add(video.watchUrl());
            ProcessBuilder pb = new ProcessBuilder(command);
            pb.redirectErrorStream(true);
            pb.environment().put("PYTHONIOENCODING", "utf-8");
            pb.environment().put("PYTHONUTF8", "1");
            Process p = pb.start();
            process = p;
            if (cancelled) {
                p.destroy();
            }

            List<String> tail = new ArrayList<>();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.startsWith(PROGRESS_PREFIX)) {
                        parseProgressLine(line.substring(PROGRESS_PREFIX.length()));
                    } else if (line.contains("[Merger]") || line.contains("[VideoRemuxer]")
                            || line.contains("Merging formats")) {
                        emit(new DownloadProgress(video.id, DownloadProgress.Stage.MERGING, 100, "", "",
                                "Finalizando arquivo MP4..."));
                    } else if (!line.isBlank()) {
                        tail.add(line.trim());
                        if (tail.size() > 30) {
                            tail.remove(0);
                        }
                    }
                }
            }
            int exit = p.waitFor();
            return new Exec(exit, String.join("\n", tail));
        }

        private void run() {
            Path recordFile = null;
            try {
                emit(DownloadProgress.preparing(video.id));
                AppSettings s = settings.get();
                // Vídeos baixados no mesmo dia ficam juntos na pasta do dia.
                Path downloadDir = paths.dailyDownloadDir(s.downloadDir, java.time.LocalDate.now());
                Files.createDirectories(downloadDir);
                recordFile = paths.tmpDir().resolve("dl-" + video.id + "-" + System.nanoTime() + ".path");

                int maxHeight = s.maxHeight;
                Path ffmpegDir = findFfmpegDir(paths.appHome());
                boolean canMerge = ffmpegDir != null;
                String format = formatSelector(canMerge, maxHeight);
                String outputTemplate = downloadDir.resolve("%(title).80s [%(id)s].%(ext)s").toString();

                List<String> args = new ArrayList<>();
                args.add("--newline");
                args.add("--progress");
                args.add("--no-color");
                args.add("--no-warnings");
                args.add("--no-playlist");
                args.add("--socket-timeout");
                args.add("15");
                args.add("--progress-template");
                args.add("download:" + PROGRESS_PREFIX
                        + "%(progress._percent_str)s|%(progress._speed_str)s|%(progress._eta_str)s");
                args.add("-f");
                args.add(format);
                if (canMerge) {
                    // Sem o ffmpeg o yt-dlp não junta vídeo e áudio; nesse caso o
                    // formato pedido acima já é um arquivo único com áudio.
                    args.add("--ffmpeg-location");
                    args.add(ffmpegDir.toAbsolutePath().toString());
                    args.add("--merge-output-format");
                    args.add("mp4");
                }
                args.add("-o");
                args.add(outputTemplate);
                args.add("--print-to-file");
                args.add("after_move:filepath");
                args.add(recordFile.toString());

                List<String> auth = new ArrayList<>(ytDlp.authOptions());
                Exec exec = execute(args, auth);
                if (cancelled) {
                    emit(DownloadProgress.cancelled(video.id));
                    return;
                }
                if (exec.exit != 0) {
                    String raw = exec.tail;
                    // O YouTube às vezes exige verificação ("confirme que você não é um robô").
                    // Nesse caso repetimos uma vez usando os cookies do navegador padrão do computador.
                    List<String> auto = auth.isEmpty() ? ytDlp.autoCookieOptions() : List.of();
                    if (YtDlp.isBotCheck(raw) && !auto.isEmpty()) {
                        pass = 1;
                        maxSeen = 0;
                        try {
                            Files.deleteIfExists(recordFile);
                        } catch (IOException ignored) {
                        }
                        emit(new DownloadProgress(video.id, DownloadProgress.Stage.PREPARING, 0, "", "",
                                "YouTube pediu verificação — tentando com os cookies do navegador padrão..."));
                        exec = execute(args, auto);
                        if (cancelled) {
                            emit(DownloadProgress.cancelled(video.id));
                            return;
                        }
                        if (exec.exit != 0) {
                            emit(DownloadProgress.error(video.id, YtDlp.friendlyError(exec.tail)));
                            return;
                        }
                    } else {
                        emit(DownloadProgress.error(video.id, YtDlp.friendlyError(raw)));
                        return;
                    }
                }

                Path file = resolveDownloadedFile(recordFile, downloadDir);
                if (file == null) {
                    emit(DownloadProgress.error(video.id,
                            "O download terminou, mas o arquivo final não foi encontrado em " + downloadDir));
                    return;
                }
                DownloadRecord record = new DownloadRecord();
                record.videoId = video.id;
                record.title = video.title;
                record.channel = video.channel;
                record.path = file.toAbsolutePath().toString();
                record.sizeBytes = Files.size(file);
                record.downloadedAt = System.currentTimeMillis();
                store.put(record);
                // O yt-dlp baixa vídeo e áudio em arquivos separados (.fNNN.mp4 e .fNNN.m4a)
                // e os junta no arquivo final; se alguma sobra ficar para trás, é apagada aqui.
                DownloadFiles.deleteLeftovers(file, video.id);
                emit(new DownloadProgress(video.id, DownloadProgress.Stage.DONE, 100, "", "",
                        "Download concluído · " + file.getFileName()));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                emit(DownloadProgress.cancelled(video.id));
            } catch (Exception e) {
                if (cancelled) {
                    emit(DownloadProgress.cancelled(video.id));
                } else {
                    emit(DownloadProgress.error(video.id, friendly(e)));
                }
            } finally {
                done = true;
                active.remove(video.id, this);
                notifyState(null);
                if (recordFile != null) {
                    try {
                        Files.deleteIfExists(recordFile);
                    } catch (IOException ignored) {
                    }
                }
            }
        }

        private void parseProgressLine(String payload) {
            String[] parts = payload.split("\\|", -1);
            double percent = parts.length > 0 ? parsePercent(parts[0]) : -1;
            if (percent >= 0) {
                // Depois do primeiro arquivo (100%) o yt-dlp começa o segundo
                // (o áudio) do zero; isso não é uma regressão do download.
                if (percent + 5 < maxSeen && maxSeen >= 50) {
                    pass++;
                    maxSeen = 0;
                }
                maxSeen = Math.max(maxSeen, percent);
                percent = Math.max(0, Math.min(100, percent));
            }
            String speed = parts.length > 1 ? parts[1].trim() : "";
            String eta = parts.length > 2 ? parts[2].trim() : "";
            if (isUnknown(speed)) {
                speed = "";
            }
            if (isUnknown(eta)) {
                eta = "";
            }
            String label;
            if (percent < 0) {
                label = "…";
            } else if (pass > 1) {
                label = String.format(Locale.forLanguageTag("pt-BR"), "áudio %.0f%%", percent);
            } else {
                label = String.format(Locale.forLanguageTag("pt-BR"), "%.0f%%", percent);
            }
            emit(new DownloadProgress(video.id, DownloadProgress.Stage.DOWNLOADING, percent, speed, eta, label));
        }


        private Path resolveDownloadedFile(Path recordFile, Path downloadDir) {
            try {
                if (recordFile != null && Files.isRegularFile(recordFile)) {
                    for (String line : Files.readAllLines(recordFile, StandardCharsets.UTF_8)) {
                        if (!line.isBlank()) {
                            Path candidate = Path.of(line.trim());
                            if (Files.isRegularFile(candidate)) {
                                return candidate;
                            }
                        }
                    }
                }
            } catch (IOException ignored) {
            }
            String marker = "[" + video.id + "]";
            try (Stream<Path> stream = Files.list(downloadDir)) {
                return stream
                        .filter(Files::isRegularFile)
                        .filter(p -> p.getFileName().toString().contains(marker))
                        .filter(p -> {
                            String n = p.getFileName().toString().toLowerCase(Locale.ROOT);
                            return n.endsWith(".mp4") || n.endsWith(".mkv") || n.endsWith(".webm");
                        })
                        .max((a, b) -> Long.compare(lastModified(a), lastModified(b)))
                        .orElse(null);
            } catch (IOException e) {
                return null;
            }
        }

        private long lastModified(Path p) {
            try {
                return Files.getLastModifiedTime(p).toMillis();
            } catch (IOException e) {
                return 0;
            }
        }

        private String friendly(Exception e) {
            String msg = e.getMessage();
            if (msg == null || msg.isBlank()) {
                msg = e.getClass().getSimpleName();
            }
            return "Falha no download: " + msg;
        }
    }

    /** Converte "  36.0%" em 36.0; devolve -1 quando o yt-dlp não sabe o total ("N/A"). */
    static double parsePercent(String raw) {
        if (raw == null) {
            return -1;
        }
        String p = raw.replace("%", "").replace(",", ".").trim();
        try {
            return Double.parseDouble(p);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** Valores que o yt-dlp usa quando não tem a informação ("NA", "Unknown B/s"...). */
    static boolean isUnknown(String value) {
        if (value == null) {
            return true;
        }
        String v = value.trim().toLowerCase(Locale.ROOT);
        return v.isEmpty() || v.equals("na") || v.equals("n/a") || v.contains("unknown");
    }

    /**
     * Seletor de formato passado ao yt-dlp. Com ffmpeg, vídeo e áudio são baixados
     * separados (melhor qualidade, até {@code maxHeight}) e juntados num MP4; sem
     * ffmpeg a junção não é possível, então é pedido um arquivo único que já tenha
     * áudio (os formatos progressivos do YouTube vão até 720p).
     */
    static String formatSelector(boolean ffmpegAvailable, int maxHeight) {
        if (ffmpegAvailable) {
            return "bv*[ext=mp4][vcodec^=avc1][height<=" + maxHeight + "]+ba[ext=m4a]/"
                    + "bv*[height<=" + maxHeight + "]+ba/b[ext=mp4]/b";
        }
        return "b[ext=mp4][vcodec!=none][acodec!=none][height<=" + maxHeight + "]/"
                + "b[vcodec!=none][acodec!=none]/b[ext=mp4]/b";
    }

    /**
     * Pasta que contém o ffmpeg: variável PALCO_FFMPEG, pastas do app (bin/, tools/,
     * app/) ou o PATH do sistema. Retorna null quando não há ffmpeg disponível.
     */
    public static Path findFfmpegDir(Path appHome) {
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        String exe = windows ? "ffmpeg.exe" : "ffmpeg";
        String env = System.getenv("PALCO_FFMPEG");
        if (env != null && !env.isBlank()) {
            Path p = Path.of(env.trim());
            if (Files.isRegularFile(p)) {
                return p.toAbsolutePath().getParent();
            }
            if (Files.isDirectory(p) && Files.isRegularFile(p.resolve(exe))) {
                return p.toAbsolutePath();
            }
        }
        if (appHome != null) {
            for (Path dir : List.of(appHome.resolve("bin"), appHome.resolve("tools"), appHome.resolve("app"), appHome)) {
                if (Files.isRegularFile(dir.resolve(exe))) {
                    return dir.toAbsolutePath();
                }
            }
        }
        String pathEnv = System.getenv("PATH");
        if (pathEnv != null) {
            for (String entry : pathEnv.split(java.io.File.pathSeparator)) {
                if (entry == null || entry.isBlank()) {
                    continue;
                }
                try {
                    Path dir = Path.of(entry.trim());
                    if (Files.isRegularFile(dir.resolve(exe))) {
                        return dir.toAbsolutePath();
                    }
                } catch (RuntimeException ignored) {
                }
            }
        }
        return null;
    }
}

