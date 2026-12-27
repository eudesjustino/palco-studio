package br.com.palco;

import br.com.palco.api.LocalApiServer;
import br.com.palco.core.AppPaths;
import br.com.palco.core.AppSettings;
import br.com.palco.core.Diag;
import br.com.palco.core.SettingsStore;
import br.com.palco.download.DownloadService;
import br.com.palco.download.DownloadStore;
import br.com.palco.media.PlaybackService;
import br.com.palco.media.YtDlpStreamResolver;
import br.com.palco.media.source.SourceBroker;
import br.com.palco.media.source.SourceHealthStore;
import br.com.palco.playlist.PlaylistService;
import br.com.palco.playlist.QueueStore;
import br.com.palco.search.SearchService;
import br.com.palco.search.InnerTubeSearchProvider;
import br.com.palco.search.YtDlpSearchProvider;
import br.com.palco.thumbnail.ThumbnailService;
import br.com.palco.ytdlp.YtDlp;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;

/**
 * Raiz de composição: cria e conecta os serviços uma única vez.
 */
public final class AppContext implements AutoCloseable {
    public final AppPaths paths;
    public final ObjectMapper mapper;
    public final SettingsStore settingsStore;
    public final YtDlp ytDlp;
    public final SearchService searchService;
    public final DownloadStore downloadStore;
    public final DownloadService downloadService;
    public final PlaylistService playlist;
    /** Persistência da fila entre execuções (queue.json). */
    public final QueueStore queueStore;
    public final YtDlpStreamResolver streamResolver;
    /** Intermediário das fontes: escolhe o plano de acesso por saúde, com hedge e plano grudado persistido. */
    public final SourceBroker sourceBroker;
    public final PlaybackService playback;
    public final ThumbnailService thumbnails;
    /** API local (127.0.0.1) que o plugin do navegador usa para ler e alterar a fila. */
    public final LocalApiServer apiServer;
    private final InnerTubeSearchProvider innerTubeSearch;

    private AppContext(AppPaths paths, BootProgress progress) {
        this.paths = paths;
        try {
            progress.update(0.06, "Criando as pastas do aplicativo…");
            paths.createDirectories();
        } catch (IOException e) {
            throw new IllegalStateException("Não foi possível criar os diretórios do app em " + paths.dataDir(), e);
        }
        // Log de diagnóstico da reprodução (logs/palco.log).
        Diag.init(paths.logsDir());
        progress.update(0.08, "Lendo as configurações…");
        this.mapper = new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
        this.settingsStore = new SettingsStore(paths.settingsFile(), mapper);
        this.ytDlp = new YtDlp(paths, settingsStore::settings);
        // Busca direta na API do YouTube (rápida); o yt-dlp entra como reserva.
        progress.update(0.17, "Preparando a busca no YouTube…");
        YtDlpSearchProvider ytDlpSearch = new YtDlpSearchProvider(ytDlp, mapper);
        InnerTubeSearchProvider searchProvider = new InnerTubeSearchProvider(mapper, ytDlpSearch);
        this.innerTubeSearch = searchProvider;
        this.searchService = new SearchService(searchProvider, settingsStore::settings);
        progress.update(0.24, "Carregando os downloads…");
        this.downloadStore = new DownloadStore(paths.downloadsIndex(), mapper);
        this.downloadService = new DownloadService(ytDlp, downloadStore, paths, settingsStore::settings);
        this.playlist = new PlaylistService();
        // A fila montada pelo operador fica salva em queue.json e volta na próxima abertura.
        progress.update(0.25, "Restaurando a fila…");
        this.queueStore = new QueueStore(paths.queueFile(), mapper);
        int restored = queueStore.restore(playlist);
        if (restored > 0) {
            System.out.println("[Palco] Fila restaurada com " + restored + (restored == 1 ? " vídeo." : " vídeos."));
        }
        queueStore.attach(playlist);
        progress.update(0.27, "Preparando o player…");
        this.streamResolver = new YtDlpStreamResolver(ytDlp, downloadStore, settingsStore::settings);
        this.sourceBroker = new SourceBroker(streamResolver,
                new SourceHealthStore(paths.dataDir().resolve("source-health.json")),
                SourceBroker.DEFAULT_HEDGE_DELAY_MS, () -> settingsStore.settings().maxHeight);
        this.playback = new PlaybackService(sourceBroker, playlist, downloadStore,
                settingsStore, settingsStore::settings, paths.appHome(), paths.tmpDir());
        progress.update(0.28, "Preparando as miniaturas…");
        this.thumbnails = new ThumbnailService(paths.thumbnailsDir());
        // Miniaturas não ficam para sempre: limpeza por idade/tamanho ao iniciar e a cada 6 h.
        this.thumbnails.startMaintenance();
        progress.update(0.29, "Preparando a API do plugin do navegador…");
        this.apiServer = new LocalApiServer(playlist, downloadStore, downloadService, streamResolver, playback,
                thumbnails, mapper);
    }

    /**
     * Tarefas de fundo que não são necessárias para a janela abrir: aquecimento
     * da busca no YouTube, verificação da versão do yt-dlp, limpeza de sobras
     * de downloads antigos (áudio .m4a, partes .part) e a API local do plugin
     * do navegador. O {@code PalcoApp} chama este método depois que a tela do
     * operador já está visível, para o app abrir mais rápido e não disputar
     * CPU/rede com o carregamento da interface.
     */
    public void startBackgroundWork() {
        Thread.ofVirtual().name("palco-yt-warmup").start(innerTubeSearch::warmUp);
        Thread.ofVirtual().name("palco-ytdlp-probe").start(ytDlp::probe);
        Thread.ofVirtual().name("palco-dl-sweep").start(downloadStore::cleanupLeftovers);
        Thread.ofVirtual().name("palco-plugin-api").start(() -> applyPluginSettings(settings()));
        // Arquivo de cookies automático do Palco: exporta os cookies do navegador
        // padrão para <pasta de dados>/cookies.txt (o operador não configura nada).
        // Roda antes da pré-carga para o primeiro link já sair com os cookies.
        Thread.ofVirtual().name("palco-cookies").start(() -> ytDlp.cookies().ensureFresh());
        // Já deixa o primeiro vídeo da fila pronto: o primeiro clique em Prévia
        // ou no show abre sem esperar o yt-dlp.
        Thread.ofVirtual().name("palco-prefetch-fila").start(() -> {
            ytDlp.cookies().ensureFresh();
            if (!playlist.items().isEmpty()) {
                sourceBroker.prefetch(playlist.items().get(0));
            }
        });
    }

    /** Sobe/derruba (ou reinicia) a API local do plugin conforme as configurações. */
    public void applyPluginSettings(AppSettings settings) {
        apiServer.apply(settings.pluginEnabled, settings.pluginPort);
    }

    public static AppContext create() {
        return create(BootProgress.NONE);
    }

    /** Cria os serviços avisando o splash, etapa por etapa, o que está sendo carregado. */
    public static AppContext create(BootProgress progress) {
        BootProgress sink = progress == null ? BootProgress.NONE : progress;
        AppContext context = new AppContext(AppPaths.create(), sink);
        sink.update(0.30, "Serviços prontos");
        return context;
    }

    public AppSettings settings() {
        return settingsStore.settings();
    }

    public synchronized void saveSettings(AppSettings newSettings) {
        newSettings.validate();
        settingsStore.replace(newSettings);
        playback.applySettings();
        applyPluginSettings(newSettings);
    }

    @Override
    public void close() {
        try {
            queueStore.close();
        } catch (RuntimeException ignored) {
            // encerramento best-effort
        }
        apiServer.close();
        playback.shutdown();
        thumbnails.shutdown();
    }
}
