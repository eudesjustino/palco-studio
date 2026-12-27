package br.com.palco.core;

/**
 * Configurações persistidas do Palco Studio.
 * Os campos são públicos para simplificar a serialização com Jackson.
 */
public class AppSettings {
    // Telas
    public int operatorScreen = 0;
    public int showScreen = 1;
    public boolean operatorMaximized = true;

    // Tela do show
    public boolean showAlwaysOnTop = true;
    public boolean showCloseAtQueueEnd = true;
    public boolean showHideCursor = true;
    public int showVolume = 80;
    /** Show silenciado: o próximo vídeo já começa sem som, como o operador deixou. */
    public boolean showMuted = false;
    public boolean autoAdvance = false;
    /**
     * Aba "Ao vivo" quadro a quadro (padrão): o show decodifica o vídeo uma vez
     * e a mesma imagem vai para a tela do show e para a aba "Ao vivo". Quando
     * desligado, a aba usa um segundo player (espelho) como reserva.
     */
    public boolean showMirrorFrameExact = true;
    /**
     * Imagem de espera da tela do show (arquivo .png/.jpg escolhido na
     * Administração): aparece enquanto o vídeo carrega. Vazio = tela preta (padrão).
     */
    public String showIdleImage = "";

    // Prévia do operador
    public int previewVolume = 60;

    // Fade-out (Administração → Fade-out)
    /** Duração (ms) do fade-out no fim de cada vídeo; 0 desliga. */
    public int fadeOutMs = 1500;
    /** Duração (ms) do fade ao clicar em "Encerrar show"; 0 fecha na hora. */
    public int showStopFadeMs = 700;

    // Reprodução / busca
    public int maxHeight = 1080;
    public int searchLimit = 20;

    // Cache local (Fase C): o que já foi baixado fica em <dados do usuário>/cache
    /** Teto de espaço do cache local, em MB (fixados não são removidos por espaço). */
    public int cacheMaxMb = 2048;
    /** Quantos segundos de vídeo a pré-carga guarda por item da Fila (ou o vídeo inteiro se fixado). */
    public int cachePrefetchSeconds = 10;
    /** Modo culto: fixa a Fila inteira e pré-carrega cada vídeo por inteiro. */
    public boolean cultoMode = false;

    // Plugin do navegador (extensão do Chrome/Edge que adiciona vídeos do YouTube à fila)
    public boolean pluginEnabled = true;
    public int pluginPort = 47810;

    // Dependências externas
    public String ytDlpPath = "";
    public String cookiesFile = "";
    public String cookiesFromBrowser = "";
    public String downloadDir = "";
    /**
     * Revisão do arquivo de configurações. Arquivos antigos (sem o campo, revisão 0)
     * são migrados uma única vez em {@link #validate()}: o avanço automático passa a
     * vir desativado. Arquivos já na revisão 2 mantêm a escolha do operador.
     */
    /**
     * Motor de vídeo: {@code "auto"} (libmpv quando instalada; senão VLC),
     * {@code "mpv"} (libmpv) ou {@code "vlc"} (VLC). Vale na próxima abertura.
     */
    public String videoEngine = "auto";

    public int settingsRevision = 0;

    public void validate() {
        if (settingsRevision < 2) {
            // Migração: quem já usava o app tinha o avanço automático ligado por padrão.
            autoAdvance = false;
            settingsRevision = 2;
        }
        operatorScreen = Math.max(0, operatorScreen);
        showScreen = Math.max(0, showScreen);
        showVolume = clamp(showVolume, 0, 100);
        previewVolume = clamp(previewVolume, 0, 100);
        fadeOutMs = clamp(fadeOutMs, 0, 10_000);
        showStopFadeMs = clamp(showStopFadeMs, 0, 5_000);
        searchLimit = clamp(searchLimit, 4, 50);
        cacheMaxMb = clamp(cacheMaxMb, 256, 102_400);
        cachePrefetchSeconds = clamp(cachePrefetchSeconds, 3, 120);
        if (maxHeight != 720 && maxHeight != 1080 && maxHeight != 1440 && maxHeight != 2160) {
            maxHeight = 1080;
        }
        ytDlpPath = safe(ytDlpPath);
        cookiesFile = safe(cookiesFile);
        cookiesFromBrowser = safe(cookiesFromBrowser);
        downloadDir = safe(downloadDir);
        showIdleImage = safe(showIdleImage);
        pluginPort = clamp(pluginPort, 1024, 65535);
        String engine = videoEngine == null ? "" : videoEngine.trim().toLowerCase(java.util.Locale.ROOT);
        videoEngine = engine.equals("mpv") || engine.equals("vlc") ? engine : "auto";
    }

    public AppSettings copy() {
        AppSettings c = new AppSettings();
        c.operatorScreen = operatorScreen;
        c.showScreen = showScreen;
        c.operatorMaximized = operatorMaximized;
        c.showAlwaysOnTop = showAlwaysOnTop;
        c.showCloseAtQueueEnd = showCloseAtQueueEnd;
        c.showHideCursor = showHideCursor;
        c.showVolume = showVolume;
        c.showMuted = showMuted;
        c.autoAdvance = autoAdvance;
        c.showMirrorFrameExact = showMirrorFrameExact;
        c.showIdleImage = showIdleImage;
        c.videoEngine = videoEngine;
        c.previewVolume = previewVolume;
        c.fadeOutMs = fadeOutMs;
        c.showStopFadeMs = showStopFadeMs;
        c.maxHeight = maxHeight;
        c.searchLimit = searchLimit;
        c.cacheMaxMb = cacheMaxMb;
        c.cachePrefetchSeconds = cachePrefetchSeconds;
        c.cultoMode = cultoMode;
        c.pluginEnabled = pluginEnabled;
        c.pluginPort = pluginPort;
        c.ytDlpPath = ytDlpPath;
        c.cookiesFile = cookiesFile;
        c.cookiesFromBrowser = cookiesFromBrowser;
        c.downloadDir = downloadDir;
        c.settingsRevision = settingsRevision;
        return c;
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static String safe(String value) {
        return value == null ? "" : value.trim();
    }
}
