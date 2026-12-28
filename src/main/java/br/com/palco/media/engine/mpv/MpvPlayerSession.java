package br.com.palco.media.engine.mpv;

import br.com.palco.core.Diag;
import br.com.palco.media.FadeOut;
import br.com.palco.media.LiveFrames;
import br.com.palco.media.PlaybackSource;
import br.com.palco.media.engine.PlaybackEngine;
import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.ptr.PointerByReference;
import com.sun.jna.ptr.PointerByReference;
import com.sun.jna.StringArray;
import com.sun.jna.Structure;

import java.nio.ByteBuffer;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

/**
 * Sessão de reprodução sobre a libmpv — o motor de produção do Palco Studio.
 *
 * <p>Como funciona: um {@code mpv_handle} próprio por sessão (prévia, show,
 * espelho), configurado sem ler a configuração do usuário e sem janela
 * ({@code vo=libmpv}). O vídeo é decodificado pelo mpv e entregue por
 * renderização por software (BGRA) em um buffer nosso, que é copiado para o
 * {@link LiveFrames} — exatamente o mesmo caminho de quadros do VLC, então a
 * tela do show e a aba "Ao vivo" continuam mostrando o mesmo quadro, com uma
 * única decodificação.</p>
 *
 * <p>Três threads por sessão: a de eventos ({@code mpv_wait_event}), a de
 * renderização (verifica {@code mpv_render_context_update} e desenha o quadro)
 * e a de controle (comandos e propriedades, nunca na thread da interface).</p>
 *
 * <p>Semântica espelhada da {@link br.com.palco.media.PlayerSession} (VLC):
 * mesmo contrato de {@link PlaybackEngine}, mesmo fade de volume, mesmo
 * tratamento de mudo/volume, mesmo início em um ponto ({@code start} ou salto
 * exato), DASH com faixa de áudio separada ({@code audio-file}).</p>
 */
public final class MpvPlayerSession implements PlaybackEngine {

    // ---- constantes da API do mpv --------------------------------------------

    private static final int EVENT_SHUTDOWN = 1;
    private static final int EVENT_LOG_MESSAGE = 2;
    private static final int EVENT_END_FILE = 7;
    private static final int EVENT_FILE_LOADED = 8;
    private static final int EVENT_VIDEO_RECONFIG = 17;
    private static final int EVENT_PROPERTY_CHANGE = 22;

    private static final int FORMAT_NONE = 0;
    private static final int FORMAT_STRING = 1;
    private static final int FORMAT_FLAG = 3;
    private static final int FORMAT_INT64 = 4;
    private static final int FORMAT_DOUBLE = 5;
    private static final int FORMAT_NODE = 6;
    private static final int FORMAT_NODE_ARRAY = 7;

    private static final int END_REASON_EOF = 0;
    private static final int END_REASON_STOP = 2;
    private static final int END_REASON_QUIT = 3;
    private static final int END_REASON_ERROR = 4;

    private static final int RENDER_PARAM_API_TYPE = 1;
    private static final int RENDER_PARAM_SW_SIZE = 17;
    private static final int RENDER_PARAM_SW_FORMAT = 18;
    private static final int RENDER_PARAM_SW_STRIDE = 19;
    private static final int RENDER_PARAM_SW_POINTER = 20;
    private static final long RENDER_UPDATE_FRAME = 1L;

    /** Quantos avisos do mpv vão para o log por sessão (evita enxurrada em stream ruim). */
    private static final int MAX_LOG_MESSAGES = 40;
    /** Intervalo mínimo entre avisos de tempo entregues ao listener (o VLC avisa a cada ~250 ms). */
    private static final long TIME_EMIT_INTERVAL_MS = 90;

    // ---- estruturas do mpv ---------------------------------------------------

    @Structure.FieldOrder({"eventId", "error", "replyUserdata", "data"})
    public static class MpvEvent extends Structure {
        public int eventId;
        public int error;
        public long replyUserdata;
        public Pointer data;

        public MpvEvent(Pointer p) {
            super(p);
            read();
        }
    }

    @Structure.FieldOrder({"name", "format", "data"})
    public static class MpvEventProperty extends Structure {
        public Pointer name;
        public int format;
        public Pointer data;

        public MpvEventProperty(Pointer p) {
            super(p);
            read();
        }
    }

    @Structure.FieldOrder({"reason", "error", "playlistEntryId", "playlistInsertId", "playlistInsertNumEntries"})
    public static class MpvEventEndFile extends Structure {
        public int reason;
        public int error;
        public long playlistEntryId;
        public long playlistInsertId;
        public int playlistInsertNumEntries;

        public MpvEventEndFile(Pointer p) {
            super(p);
            read();
        }
    }

    @Structure.FieldOrder({"prefix", "level", "text", "logLevel"})
    public static class MpvEventLogMessage extends Structure {
        public Pointer prefix;
        public Pointer level;
        public Pointer text;
        public int logLevel;

        public MpvEventLogMessage(Pointer p) {
            super(p);
            read();
        }
    }

    @Structure.FieldOrder({"type", "data"})
    public static class RenderParam extends Structure {
        public int type;
        public Pointer data;
    }

    /** {@code mpv_node}: união (ponteiro/int64/double) + formato. */
    @Structure.FieldOrder({"u", "format"})
    public static class MpvNode extends Structure {
        public Pointer u;
        public int format;
    }

    /** {@code mpv_node_list}: quantidade, nós e chaves (nulo em arrays). */
    @Structure.FieldOrder({"num", "values", "keys"})
    public static class MpvNodeList extends Structure {
        public int num;
        public Pointer values;
        public Pointer keys;
    }

    // ---- estado --------------------------------------------------------------

    private final MpvLibrary lib;
    private final Pointer handle;
    private Pointer renderCtx;
    private final LiveFrames frames;
    private final String name;
    private final boolean silent;
    private final Listener listener;
    private final String version;

    private final ExecutorService control;
    private final ExecutorService closer;
    private final Thread eventThread;
    private final Thread renderThread;

    private volatile boolean released;
    private volatile boolean stopRequested;
    private volatile int desiredVolume = 80;
    private volatile boolean desiredMute;
    private volatile double fadeFactor = 1.0;
    private volatile boolean fading;
    private volatile boolean manualFade;
    private volatile long lengthMillis;
    private volatile long timeMillis;
    private volatile boolean paused;
    private volatile boolean fileLoaded;
    /** A saída de áudio desta mídia já foi registrada no log (só a thread de eventos mexe). */
    private volatile boolean audioOutputLogged;
    /** Ponto (ms) para salto exato logo após o arquivo carregar; -1 quando não há. */
    private volatile long pendingSeekMillis = -1;
    /** Tamanho atual do quadro (dwidth x dheight); 0 = consultar. */
    private volatile int frameWidth;
    private volatile int frameHeight;

    // Só a thread de renderização mexe nestes:
    private ByteBuffer renderBuffer;
    private int renderBufferW;
    private int renderBufferH;

    // Só a thread de eventos mexe nestes:
    private long lastTimeEmitAt;
    private long lastEmittedMs = -1;
    private int logMessages;
    private long lastRenderErrorLogAt;

    public MpvPlayerSession(MpvLibrary lib, LiveFrames frames, String name, boolean silent, Listener listener) {
        this.lib = lib;
        this.frames = frames;
        this.name = name;
        this.silent = silent;
        this.listener = listener;
        this.control = Executors.newSingleThreadExecutor(
                r -> Thread.ofVirtual().name("palco-mpv-ctl-" + name).unstarted(r));
        this.closer = Executors.newSingleThreadExecutor(
                r -> Thread.ofVirtual().name("palco-mpv-close-" + name).unstarted(r));
        Pointer h = lib.mpv_create();
        if (h == null) {
            throw new IllegalStateException("libmpv não devolveu um player (mpv_create).");
        }
        this.handle = h;
        String v = "";
        try {
            // Opções antes de inicializar: nada da configuração do usuário, sem
            // terminal, sem scripts, sem janela própria (os quadros vêm pelo
            // render por software), sem hwdec (o render é por software).
            option("config", "no");
            option("terminal", "no");
            option("input-default-bindings", "no");
            option("input-vo-keyboard", "no");
            option("osc", "no");
            option("osd-level", "0");
            option("load-scripts", "no");
            option("ytdl", "no");
            option("idle", "yes");
            option("force-window", "no");
            option("vo", "libmpv");
            option("hwdec", "no");
            // Saída de áudio: em produção vale a escolha automática do próprio
            // mpv (o padrão de --ao é uma lista vazia — ele tenta os drivers do
            // sistema: wasapi no Windows, pulse/alsa no Linux…). "null" na
            // sessão muda (espelho do show) e nos testes sem placa de som
            // (-Dpalco.mpv.ao=null). "auto" NÃO é um driver do mpv: com
            // --ao=auto o mpv respondia "Audio output auto not found!" e caía
            // calado na saída nula (vídeo tocando sem som); por isso um valor
            // "auto" vindo de fora é ignorado.
            if (silent) {
                option("ao", "null");
            } else {
                String ao = System.getProperty("palco.mpv.ao", "").trim();
                if (!ao.isEmpty() && !"auto".equalsIgnoreCase(ao)) {
                    option("ao", ao);
                }
            }
            // Sem dispositivo de som (máquina sem placa, saída ocupada): em vez de
            // falhar a abertura do áudio, usa a saída nula e o vídeo toca sem som
            // — o mesmo comportamento do VLC. Sem isso o fim do arquivo chega
            // como erro ("audio output initialization failed") e o Palco trataria
            // o fim natural como falha.
            option("audio-fallback-to-null", "yes");
            option("audio-client-name", "Palco Studio");
            option("cache", "yes");
            option("demuxer-max-bytes", "64MiB");
            option("demuxer-max-back-bytes", "16MiB");
            option("demuxer-readahead-secs", "20");
            option("hr-seek", "yes");
            option("audio-display", "no");
            option("video-sync", "audio");
            option("framedrop", "vo");
            option("keep-open", "no");
            option("resume-playback", "no");
            option("sub-auto", "no");
            option("sid", "no");
            option("msg-level", "all=warn");
            int rc = lib.mpv_initialize(handle);
            if (rc < 0) {
                throw new IllegalStateException("mpv_initialize falhou: " + lib.mpv_error_string(rc));
            }
            try {
                Pointer s = lib.mpv_get_property_string(handle, "mpv-version");
                if (s != null) {
                    v = s.getString(0);
                    lib.mpv_free(s);
                }
            } catch (Throwable ignored) {
            }
            lib.mpv_request_log_messages(handle, "warn");
            observe("time-pos", FORMAT_DOUBLE);
            observe("duration", FORMAT_DOUBLE);
            observe("pause", FORMAT_FLAG);
            observe("paused-for-cache", FORMAT_FLAG);
            if (frames != null) {
                createRenderContext();
            }
        } catch (RuntimeException | Error e) {
            try {
                lib.mpv_terminate_destroy(handle);
            } catch (Throwable ignored) {
            }
            throw e;
        }
        this.version = v == null ? "" : v.trim();
        this.eventThread = Thread.ofPlatform().daemon(true).name("palco-mpv-events-" + name)
                .unstarted(this::eventLoop);
        this.renderThread = renderCtx != null
                ? Thread.ofPlatform().daemon(true).name("palco-mpv-render-" + name).unstarted(this::renderLoop)
                : null;
        eventThread.start();
        if (renderThread != null) {
            renderThread.start();
        }
    }

    // ---- PlaybackEngine: identidade -------------------------------------------

    @Override
    public String engineName() {
        return "mpv";
    }

    @Override
    public String engineVersion() {
        return "libmpv" + (version.isEmpty() ? "" : " (" + version + ")");
    }

    /** Versão do mpv desta sessão (ex.: "mpv 0.37.0"). */
    public String mpvVersion() {
        return version;
    }

    // ---- PlaybackEngine: reprodução -------------------------------------------

    @Override
    public boolean play(PlaybackSource source, int volume) {
        return play(source, volume, 0L, false);
    }

    @Override
    public boolean play(PlaybackSource source, int volume, long startMillis) {
        return play(source, volume, startMillis, false);
    }

    @Override
    public boolean play(PlaybackSource source, int volume, long startMillis, boolean startBySeek) {
        if (released || source == null) {
            return false;
        }
        String target;
        if (source.local()) {
            target = source.localFile().toAbsolutePath().toString();
        } else if (source.mediaUrl() != null && !source.mediaUrl().isBlank()) {
            target = source.mediaUrl();
        } else {
            return false;
        }
        desiredVolume = clamp(volume);
        // Mídia nova: o fade do fim ainda não começou (o volume volta ao cheio).
        lengthMillis = 0;
        timeMillis = startMillis > 0 ? startMillis : 0;
        lastEmittedMs = -1;
        fadeFactor = 1.0;
        fading = false;
        manualFade = false;
        stopRequested = false;
        paused = false;
        fileLoaded = false;
        audioOutputLogged = false;
        pendingSeekMillis = startMillis > 0 && startBySeek ? startMillis : -1;
        try {
            // Ponto inicial: o mpv salta ao abrir o arquivo (hr-seek=yes), sem
            // decodificar o trecho anterior. "none" desliga o salto.
            setPropertyString("start", startMillis > 0 && !startBySeek ? secs(startMillis) : "none");
            // DASH: vídeo e áudio em faixas separadas, ambas servidas pelo relay
            // local. No mpv a faixa externa é a lista "audio-files" (o antigo
            // --audio-file é só um apelido de linha de comando); ela é passada
            // como lista de verdade — texto com ":" e "," seria dividido em
            // vários endereços e a URL quebraria.
            setStringList("audio-files", source.hasAudio() && !silent ? source.audioUrl() : null);
            setPropertyFlag("pause", false);
            if (!silent) {
                setPropertyDouble("volume", effectiveVolume());
                setPropertyFlag("mute", desiredMute);
            }
            command("loadfile", target, "replace");
            return true;
        } catch (RuntimeException e) {
            Diag.log("mpv", "[" + name + "] falha ao iniciar a mídia: " + e.getMessage());
            return false;
        }
    }

    @Override
    public void togglePause() {
        post(() -> {
            if (isPlaying()) {
                setPropertyFlag("pause", true);
            } else if (isPaused()) {
                setPropertyFlag("pause", false);
            }
        });
    }

    /**
     * Player armado: carrega a mídia já pausada no primeiro quadro e sem som
     * (o mpv abre o arquivo, decodifica o primeiro quadro e fica parado no
     * 0:00). {@link #resume()} despausa sem recarregar nada.
     */
    @Override
    public boolean cue(PlaybackSource source, int volume) {
        if (released || source == null) {
            return false;
        }
        String target;
        if (source.local()) {
            target = source.localFile().toAbsolutePath().toString();
        } else if (source.mediaUrl() != null && !source.mediaUrl().isBlank()) {
            target = source.mediaUrl();
        } else {
            return false;
        }
        desiredVolume = clamp(volume);
        lengthMillis = 0;
        timeMillis = 0;
        lastEmittedMs = -1;
        fadeFactor = 1.0;
        fading = false;
        manualFade = false;
        stopRequested = false;
        fileLoaded = false;
        audioOutputLogged = false;
        pendingSeekMillis = -1;
        try {
            setPropertyString("start", "none");
            setStringList("audio-files", source.hasAudio() && !silent ? source.audioUrl() : null);
            if (!silent) {
                setPropertyDouble("volume", effectiveVolume());
                setPropertyFlag("mute", true); // armado: nada sai pelo alto-falante até o clique
            }
            setPropertyFlag("pause", true); // carrega pausado, no primeiro quadro
            command("loadfile", target, "replace");
            return true;
        } catch (RuntimeException e) {
            Diag.log("mpv", "[" + name + "] falha ao armar a mídia: " + e.getMessage());
            return false;
        }
    }

    @Override
    public boolean resume() {
        if (released) {
            return false;
        }
        try {
            if (!silent) {
                setPropertyDouble("volume", effectiveVolume());
                setPropertyFlag("mute", desiredMute);
            }
            setPropertyFlag("pause", false);
            return true;
        } catch (RuntimeException e) {
            Diag.log("mpv", "[" + name + "] falha ao despausar a mídia armada: " + e.getMessage());
            return false;
        }
    }

    @Override
    public void pause() {
        post(() -> {
            if (isPlaying()) {
                setPropertyFlag("pause", true);
            }
        });
    }

    @Override
    public void stop() {
        stopRequested = true;
        if (!released) {
            try {
                command("stop");
            } catch (RuntimeException ignored) {
            }
        }
    }

    @Override
    public boolean isStopRequested() {
        return stopRequested;
    }

    @Override
    public void stopAsync() {
        stopRequested = true;
        if (released) {
            return;
        }
        try {
            closer.execute(() -> {
                try {
                    command("stop");
                } catch (RuntimeException ignored) {
                }
            });
        } catch (RejectedExecutionException ignored) {
        }
    }

    @Override
    public void seek(long millis) {
        if (released) {
            return;
        }
        final long requested = Math.max(0, millis);
        post(() -> {
            long length = lengthMillis;
            long target = length > 0 ? Math.min(requested, length) : requested;
            command("seek", secs(target), "absolute+exact");
        });
    }

    /**
     * O mpv não expõe um contador de bytes lidos simples; a barra de progresso
     * usa então o tempo e o buffer do relay ({@code BufferTracker} trata -1).
     */
    @Override
    public long readBytes() {
        return -1;
    }

    @Override
    public void setVolume(int volume) {
        desiredVolume = clamp(volume);
        applyAudio();
    }

    @Override
    public void fadeOutVolume(long millis) {
        if (silent || released || millis <= 0) {
            return;
        }
        manualFade = true;
        long steps = Math.max(1, millis / 40);
        Thread.ofVirtual().name("palco-fade-stop-" + name).start(() -> {
            for (long i = 1; i <= steps && !released; i++) {
                fadeFactor = Math.max(0.0, 1.0 - (double) i / (double) steps);
                applyAudio();
                try {
                    Thread.sleep(40);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        });
    }

    @Override
    public int volume() {
        return desiredVolume;
    }

    @Override
    public void setMute(boolean mute) {
        desiredMute = mute;
        applyAudio();
    }

    @Override
    public boolean isMuted() {
        return desiredMute;
    }

    @Override
    public boolean isPlaying() {
        return !released && fileLoaded && !paused;
    }

    @Override
    public boolean isPaused() {
        return !released && fileLoaded && paused;
    }

    @Override
    public long time() {
        if (released) {
            return 0;
        }
        long t = queryDoubleMillis("time-pos");
        if (t >= 0) {
            return t;
        }
        return Math.max(0, timeMillis);
    }

    @Override
    public long length() {
        if (released) {
            return 0;
        }
        if (lengthMillis > 0) {
            return lengthMillis;
        }
        long d = queryDoubleMillis("duration");
        return Math.max(0, d);
    }

    @Override
    public void release() {
        if (released) {
            return;
        }
        released = true;
        control.shutdownNow();
        closer.shutdownNow();
        destroyNative();
    }

    @Override
    public Thread releaseAsync() {
        if (released) {
            return null;
        }
        released = true;
        control.shutdownNow();
        closer.shutdownNow();
        return Thread.ofVirtual().name("palco-mpv-release-" + name).start(this::destroyNative);
    }

    /** Libera render context e player nativos (fora da thread da interface). */
    private void destroyNative() {
        if (renderThread != null) {
            joinQuietly(renderThread, 1500);
        }
        joinQuietly(eventThread, 1500);
        if (renderCtx != null) {
            try {
                lib.mpv_render_context_free(renderCtx);
            } catch (Throwable ignored) {
            }
            renderCtx = null;
        }
        try {
            lib.mpv_terminate_destroy(handle);
        } catch (Throwable ignored) {
        }
    }

    private static void joinQuietly(Thread t, long millis) {
        try {
            t.join(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ---- renderização ---------------------------------------------------------

    private void createRenderContext() {
        RenderParam[] params = (RenderParam[]) new RenderParam().toArray(2);
        Memory api = new Memory(3);
        api.setString(0, "sw");
        params[0].type = RENDER_PARAM_API_TYPE;
        params[0].data = api;
        params[1].type = 0;
        params[1].data = null;
        for (RenderParam p : params) {
            p.write();
        }
        PointerByReference ref = new PointerByReference();
        int rc = lib.mpv_render_context_create(ref, handle, params[0].getPointer());
        if (rc < 0) {
            renderCtx = null;
            Diag.log("mpv", "[" + name + "] renderização por software indisponível: " + lib.mpv_error_string(rc));
            return;
        }
        renderCtx = ref.getValue();
    }

    private void renderLoop() {
        while (!released) {
            try {
                if (renderCtx == null) {
                    Thread.sleep(20);
                    continue;
                }
                long flags = lib.mpv_render_context_update(renderCtx);
                if ((flags & RENDER_UPDATE_FRAME) != 0) {
                    renderFrame();
                } else {
                    Thread.sleep(fileLoaded && !paused ? 2 : 8);
                }
            } catch (InterruptedException e) {
                break;
            } catch (Throwable t) {
                if (!released) {
                    long now = System.currentTimeMillis();
                    if (now - lastRenderErrorLogAt > 5000) {
                        lastRenderErrorLogAt = now;
                        Diag.log("mpv", "[" + name + "] falha ao renderizar: " + t);
                    }
                    try {
                        Thread.sleep(50);
                    } catch (InterruptedException e) {
                        break;
                    }
                }
            }
        }
    }

    private void renderFrame() {
        if (released || !fileLoaded) {
            return;
        }
        int w = frameWidth;
        int h = frameHeight;
        if (w <= 0 || h <= 0) {
            queryFrameSize();
            w = frameWidth;
            h = frameHeight;
            if (w <= 0 || h <= 0) {
                return;
            }
        }
        ByteBuffer buf = ensureRenderBuffer(w, h);
        int stride = w * 4;
        Memory sizeMem = new Memory(8);
        sizeMem.setInt(0, w);
        sizeMem.setInt(4, h);
        Memory fmtMem = new Memory(8);
        fmtMem.setString(0, "bgra");
        Memory strideMem = new Memory(Native.SIZE_T_SIZE);
        if (Native.SIZE_T_SIZE == 8) {
            strideMem.setLong(0, stride);
        } else {
            strideMem.setInt(0, stride);
        }
        RenderParam[] params = (RenderParam[]) new RenderParam().toArray(5);
        params[0].type = RENDER_PARAM_SW_SIZE;
        params[0].data = sizeMem;
        params[1].type = RENDER_PARAM_SW_FORMAT;
        params[1].data = fmtMem;
        params[2].type = RENDER_PARAM_SW_STRIDE;
        params[2].data = strideMem;
        params[3].type = RENDER_PARAM_SW_POINTER;
        params[3].data = Native.getDirectBufferPointer(buf);
        params[4].type = 0;
        params[4].data = null;
        for (RenderParam p : params) {
            p.write();
        }
        int rc = lib.mpv_render_context_render(renderCtx, params[0].getPointer());
        if (rc < 0) {
            return;
        }
        lib.mpv_render_context_report_swap(renderCtx);
        LiveFrames sink = frames;
        if (sink != null) {
            sink.write(buf, w, h, stride, w, h);
        }
    }

    private ByteBuffer ensureRenderBuffer(int w, int h) {
        if (renderBuffer == null || renderBufferW != w || renderBufferH != h) {
            renderBuffer = ByteBuffer.allocateDirect(w * h * 4);
            renderBufferW = w;
            renderBufferH = h;
            Diag.log("play", "Quadro do libmpv (" + name + "): " + w + "x" + h);
        }
        return renderBuffer;
    }

    private void queryFrameSize() {
        long w = queryInt64("dwidth");
        long h = queryInt64("dheight");
        if (w > 0 && h > 0 && w <= 16384 && h <= 16384) {
            frameWidth = (int) w;
            frameHeight = (int) h;
        }
    }

    // ---- eventos ----------------------------------------------------------------

    private void eventLoop() {
        while (!released) {
            Pointer p;
            try {
                p = lib.mpv_wait_event(handle, 0.05);
            } catch (Throwable t) {
                if (!released) {
                    Diag.log("mpv", "[" + name + "] thread de eventos encerrada: " + t);
                }
                break;
            }
            if (p == null) {
                break;
            }
            MpvEvent e = new MpvEvent(p);
            int id = e.eventId;
            if (id == 0) {
                continue;
            }
            if (id == EVENT_SHUTDOWN) {
                break;
            }
            if (released) {
                break;
            }
            try {
                dispatch(e);
            } catch (Throwable t) {
                Diag.log("mpv", "[" + name + "] evento " + id + ": " + t);
            }
        }
    }

    private void dispatch(MpvEvent e) {
        switch (e.eventId) {
            case EVENT_LOG_MESSAGE -> {
                if (logMessages >= MAX_LOG_MESSAGES) {
                    return;
                }
                MpvEventLogMessage m = new MpvEventLogMessage(e.data);
                logMessages++;
                String level = str(m.level);
                String prefix = str(m.prefix);
                String text = str(m.text).trim();
                Diag.log("mpv", "[" + name + "] " + level + " " + prefix + ": " + text
                        + (logMessages == MAX_LOG_MESSAGES ? " (demais avisos do mpv omitidos)" : ""));
            }
            case EVENT_END_FILE -> {
                MpvEventEndFile ef = new MpvEventEndFile(e.data);
                fileLoaded = false;
                paused = false;
                pendingSeekMillis = -1;
                frameWidth = 0;
                frameHeight = 0;
                if (released) {
                    return;
                }
                switch (ef.reason) {
                    case END_REASON_EOF -> listener.onFinished();
                    case END_REASON_ERROR -> {
                        // Erro no fim de um arquivo que já chegou ao fim (ex.: a
                        // saída de áudio caiu nos últimos quadros) é fim natural,
                        // não falha: o vídeo foi reproduzido até o último quadro.
                        long len = lengthMillis;
                        long pos = timeMillis;
                        if (len > 0 && pos >= len - 1500) {
                            Diag.log("mpv", "[" + name + "] fim da mídia com aviso do mpv: "
                                    + lib.mpv_error_string(ef.error));
                            listener.onFinished();
                        } else {
                            Diag.log("mpv", "[" + name + "] erro ao reproduzir: " + lib.mpv_error_string(ef.error));
                            listener.onError();
                        }
                    }
                    case END_REASON_STOP, END_REASON_QUIT -> listener.onStopped();
                    default -> {
                        // redirecionamento/outros: nada a avisar
                    }
                }
            }
            case EVENT_FILE_LOADED -> {
                fileLoaded = true;
                frameWidth = 0;
                frameHeight = 0;
                queryFrameSize();
                logAudioOutput();
                long seek = pendingSeekMillis;
                if (seek >= 0) {
                    pendingSeekMillis = -1;
                    try {
                        command("seek", secs(seek), "absolute+exact");
                    } catch (RuntimeException ignored) {
                    }
                }
                if (released) {
                    return;
                }
                if (paused) {
                    listener.onPaused();
                } else {
                    listener.onPlaying();
                }
            }
            case EVENT_VIDEO_RECONFIG -> {
                frameWidth = 0;
                frameHeight = 0;
                queryFrameSize();
            }
            case EVENT_PROPERTY_CHANGE -> handleProperty(e);
            default -> {
            }
        }
    }

    private void handleProperty(MpvEvent e) {
        MpvEventProperty prop = new MpvEventProperty(e.data);
        if (prop.name == null) {
            return;
        }
        String propName = prop.name.getString(0);
        if (prop.format == FORMAT_NONE || prop.data == null) {
            return;
        }
        switch (propName) {
            case "time-pos" -> {
                if (prop.format != FORMAT_DOUBLE) {
                    return;
                }
                if (!audioOutputLogged) {
                    // O mpv pode abrir a saída de áudio alguns quadros depois do
                    // FILE_LOADED; aqui ela já existe e o log fica completo.
                    logAudioOutput();
                }
                long ms = Math.max(0, (long) Math.round(prop.data.getDouble(0) * 1000.0));
                timeMillis = ms;
                long now = System.currentTimeMillis();
                if (ms != lastEmittedMs && (now - lastTimeEmitAt >= TIME_EMIT_INTERVAL_MS || ms < lastEmittedMs)) {
                    lastEmittedMs = ms;
                    lastTimeEmitAt = now;
                    listener.onTime(ms);
                }
            }
            case "duration" -> {
                if (prop.format != FORMAT_DOUBLE) {
                    return;
                }
                long ms = Math.max(0, (long) Math.round(prop.data.getDouble(0) * 1000.0));
                if (ms > 0) {
                    lengthMillis = ms;
                    listener.onLength(ms);
                }
            }
            case "pause" -> {
                if (prop.format != FORMAT_FLAG) {
                    return;
                }
                boolean nowPaused = prop.data.getInt(0) != 0;
                if (nowPaused == paused) {
                    return;
                }
                paused = nowPaused;
                if (paused) {
                    listener.onPaused();
                } else if (fileLoaded) {
                    listener.onPlaying();
                }
            }
            case "paused-for-cache" -> {
                if (prop.format != FORMAT_FLAG) {
                    return;
                }
                boolean waiting = prop.data.getInt(0) != 0;
                listener.onBuffering(waiting ? 0f : 100f);
            }
            default -> {
            }
        }
    }

    /**
     * Registra a saída de áudio que o mpv abriu de fato (wasapi, pulse, null…)
     * e o codec da faixa — é o que permite ver no log se o som saiu pelo alto-
     * falante ou se caiu na saída nula (sem dispositivo de som).
     */
    private void logAudioOutput() {
        if (audioOutputLogged) {
            return;
        }
        String ao = propertyString("current-ao").trim();
        if (ao.isEmpty()) {
            return;
        }
        audioOutputLogged = true;
        if (silent) {
            Diag.log("mpv", "[" + name + "] saída de áudio: null (sessão muda)");
            return;
        }
        String codec = propertyString("audio-codec-name").trim();
        String saida = ao + (codec.isEmpty() ? "" : " (" + codec + ")");
        if ("null".equalsIgnoreCase(ao)) {
            Diag.log("mpv", "[" + name + "] saída de áudio: " + saida
                    + " — nenhum dispositivo de som disponível; o vídeo toca sem som");
        } else {
            Diag.log("mpv", "[" + name + "] saída de áudio: " + saida);
        }
    }

    private static String str(Pointer p) {
        if (p == null) {
            return "";
        }
        String s = p.getString(0);
        return s == null ? "" : s;
    }

    // ---- comandos e propriedades ------------------------------------------------

    private void option(String key, String value) {
        int rc = lib.mpv_set_option_string(handle, key, value);
        if (rc < 0) {
            Diag.log("mpv", "[" + name + "] opção " + key + "=" + value + " recusada: " + lib.mpv_error_string(rc));
        }
    }

    private void observe(String property, int format) {
        int rc = lib.mpv_observe_property(handle, 0L, property, format);
        if (rc < 0) {
            Diag.log("mpv", "[" + name + "] não foi possível observar " + property + ": " + lib.mpv_error_string(rc));
        }
    }

    private void setPropertyString(String key, String value) {
        int rc = lib.mpv_set_property_string(handle, key, value == null ? "" : value);
        if (rc < 0) {
            Diag.log("mpv", "[" + name + "] propriedade " + key + " recusada: " + lib.mpv_error_string(rc));
        }
    }

    private void setPropertyFlag(String key, boolean value) {
        try (Memory m = new Memory(4)) {
            m.setInt(0, value ? 1 : 0);
            lib.mpv_set_property(handle, key, FORMAT_FLAG, m);
        }
    }

    private void setPropertyDouble(String key, double value) {
        try (Memory m = new Memory(8)) {
            m.setDouble(0, value);
            lib.mpv_set_property(handle, key, FORMAT_DOUBLE, m);
        }
    }

    /** Define uma propriedade de lista de textos (ex.: {@code audio-files}) com um item, ou vazia. */
    private void setStringList(String key, String value) {
        boolean has = value != null && !value.isBlank();
        Memory text = has ? new Memory(Native.toByteArray(value).length + 1) : null;
        if (has) {
            text.setString(0, value);
        }
        MpvNode[] nodes = has ? (MpvNode[]) new MpvNode().toArray(1) : null;
        if (has) {
            nodes[0].u = text;
            nodes[0].format = FORMAT_STRING;
            nodes[0].write();
        }
        MpvNodeList list = new MpvNodeList();
        list.num = has ? 1 : 0;
        list.values = has ? nodes[0].getPointer() : null;
        list.keys = null;
        list.write();
        MpvNode root = new MpvNode();
        root.u = list.getPointer();
        root.format = FORMAT_NODE_ARRAY;
        root.write();
        int rc = lib.mpv_set_property(handle, key, FORMAT_NODE, root.getPointer());
        if (rc < 0) {
            Diag.log("mpv", "[" + name + "] propriedade " + key + " recusada: " + lib.mpv_error_string(rc));
        }
    }

    private long queryInt64(String key) {
        try (Memory m = new Memory(8)) {
            m.setLong(0, 0L);
            int rc = lib.mpv_get_property(handle, key, FORMAT_INT64, m);
            return rc < 0 ? -1 : m.getLong(0);
        }
    }

    private long queryDoubleMillis(String key) {
        try (Memory m = new Memory(8)) {
            m.setDouble(0, 0.0);
            int rc = lib.mpv_get_property(handle, key, FORMAT_DOUBLE, m);
            if (rc < 0) {
                return -1;
            }
            return Math.max(0, (long) Math.round(m.getDouble(0) * 1000.0));
        }
    }

    private void command(String... args) {
        if (released) {
            return;
        }
        StringArray array = new StringArray(args);
        int rc = lib.mpv_command(handle, array);
        if (rc < 0) {
            Diag.log("mpv", "[" + name + "] comando " + String.join(" ", args) + " falhou: " + lib.mpv_error_string(rc));
        }
    }

    private void post(Runnable task) {
        if (released) {
            return;
        }
        try {
            control.execute(() -> {
                if (released) {
                    return;
                }
                try {
                    task.run();
                } catch (RuntimeException ignored) {
                }
            });
        } catch (RejectedExecutionException ignored) {
        }
    }

    private void applyAudio() {
        post(this::applyAudioNow);
    }

    private void applyAudioNow() {
        if (silent) {
            return;
        }
        setPropertyDouble("volume", effectiveVolume());
        setPropertyFlag("mute", desiredMute);
    }

    /** Volume que o player deve estar usando agora: o desejado, já com o fade do fim. */
    private int effectiveVolume() {
        return FadeOut.volume(desiredVolume, fadeFactor);
    }

    private static int clamp(int volume) {
        return Math.max(0, Math.min(100, volume));
    }

    private static String secs(long millis) {
        return String.format(Locale.ROOT, "%.3f", Math.max(0, millis) / 1000.0);
    }

    // ---- consultas para testes (não usadas pelo aplicativo) --------------------

    /** Volume que o mpv está usando de fato (0–100), ou -1 se indisponível. */
    double mpvVolume() {
        try (Memory m = new Memory(8)) {
            m.setDouble(0, -1.0);
            int rc = lib.mpv_get_property(handle, "volume", FORMAT_DOUBLE, m);
            return rc < 0 ? -1 : m.getDouble(0);
        }
    }

    /** Lê uma propriedade de texto do mpv (ex.: {@code audio-codec-name}); vazio se indisponível. */
    String propertyString(String key) {
        if (released) {
            return "";
        }
        try {
            Pointer s = lib.mpv_get_property_string(handle, key);
            if (s == null) {
                return "";
            }
            String v = s.getString(0);
            lib.mpv_free(s);
            return v == null ? "" : v;
        } catch (Throwable ignored) {
            return "";
        }
    }

    /** Está com a reprodução carregada (arquivo aberto)? */
    boolean fileLoaded() {
        return fileLoaded;
    }
}
