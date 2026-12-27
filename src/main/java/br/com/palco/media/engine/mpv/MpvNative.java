package br.com.palco.media.engine.mpv;

import com.sun.jna.Native;
import com.sun.jna.Pointer;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Encontra e carrega a biblioteca nativa da libmpv.
 *
 * <p>Ordem de procura (a primeira que carregar e responder vence):</p>
 * <ol>
 *   <li>propriedade {@code -Dpalco.mpv.lib=<caminho>} (explícita: se falhar, não
 *       procura em outro lugar);</li>
 *   <li>variável de ambiente {@code PALCO_MPV_LIB};</li>
 *   <li>pastas do aplicativo: {@code <palco.home>/bin}, {@code <palco.home>/mpv},
 *       {@code <palco.home>/lib}, {@code <palco.home>} (o instalador/operador
 *       pode deixar {@code libmpv-2.dll} ou {@code libmpv.so.2} em
 *       {@code bin/});</li>
 *   <li>pastas do sistema ({@code /usr/lib/x86_64-linux-gnu},
 *       {@code /usr/lib/aarch64-linux-gnu}, {@code /usr/lib64},
 *       {@code /usr/lib}, {@code /usr/local/lib}, {@code /lib/...});</li>
 *   <li>pelo nome ({@code libmpv.so.2}, {@code libmpv.so}, {@code libmpv-2.dll},
 *       {@code mpv-2.dll}, {@code libmpv.dylib}) — deixa o sistema resolver pelo
 *       caminho padrão de bibliotecas.</li>
 * </ol>
 *
 * <p>Carregar não basta: depois de carregada, a biblioteca é exercitada
 * (cria um player, lê a versão do mpv e o destrói). Só então a libmpv é dada
 * como disponível — um arquivo corrompido ou de outra arquitetura cai no
 * fallback (VLC) em vez de derrubar o app.</p>
 */
public final class MpvNative {
    private static final Object LOCK = new Object();
    private static boolean probed;
    private static MpvLibrary library;
    private static String path = "";
    private static String version = "";
    private static String error = "libmpv ainda não procurada.";
    private static volatile Path appHome;

    private MpvNative() {
    }

    /** Pasta do aplicativo (para procurar {@code bin/libmpv*}); pode ser null. */
    public static void setAppHome(Path home) {
        appHome = home;
    }

    /** libmpv carregada e funcionando? */
    public static boolean available() {
        probe();
        return library != null;
    }

    public static MpvLibrary library() {
        probe();
        return library;
    }

    /** Versão do mpv (ex.: {@code "mpv 0.37.0"}); vazio se indisponível. */
    public static String version() {
        probe();
        return version;
    }

    /** Caminho/nome pelo qual a libmpv foi carregada; vazio se indisponível. */
    public static String libraryPath() {
        probe();
        return path;
    }

    /** Motivo de a libmpv não estar disponível (vazio quando disponível). */
    public static String error() {
        probe();
        return error;
    }

    /** Esquece o resultado da procura (usado em testes). */
    static void reset() {
        synchronized (LOCK) {
            probed = false;
            library = null;
            path = "";
            version = "";
            error = "libmpv ainda não procurada.";
        }
    }

    private static void probe() {
        synchronized (LOCK) {
            if (probed) {
                return;
            }
            probed = true;
            tryLoad();
        }
    }

    private static void tryLoad() {
        String explicit = System.getProperty("palco.mpv.lib", "");
        if (explicit.isBlank()) {
            explicit = System.getenv("PALCO_MPV_LIB");
        }
        List<String> candidates = explicit == null || explicit.isBlank()
                ? candidates()
                : List.of(explicit.trim());
        List<String> failures = new ArrayList<>();
        for (String candidate : candidates) {
            try {
                MpvLibrary lib = Native.load(candidate, MpvLibrary.class);
                String v = exercise(lib);
                library = lib;
                path = candidate;
                version = v;
                error = "";
                return;
            } catch (Throwable t) {
                String msg = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
                failures.add(candidate + " (" + firstLine(msg) + ")");
            }
        }
        library = null;
        path = "";
        version = "";
        error = "libmpv não encontrada. Instale o pacote libmpv (Linux: libmpv2) ou coloque a DLL "
                + "libmpv-2.dll em " + (appHome == null ? "<pasta do app>/bin" : appHome.resolve("bin"))
                + ". O VLC continua sendo usado como reserva."
                + (failures.isEmpty() ? "" : " Tentativas: " + String.join("; ", failures.subList(0, Math.min(4, failures.size()))));
    }

    private static String firstLine(String s) {
        int i = s.indexOf('\n');
        return i < 0 ? s : s.substring(0, i);
    }

    /**
     * Exercita a biblioteca: cria um player, lê {@code mpv-version} e o destrói.
     * Devolve a versão (ou string vazia se não deu para ler).
     */
    private static String exercise(MpvLibrary lib) {
        Pointer handle = lib.mpv_create();
        if (handle == null) {
            throw new IllegalStateException("mpv_create devolveu nulo");
        }
        try {
            // Não lê a configuração do usuário nem abre terminal: só o suficiente
            // para confirmar que a biblioteca funciona.
            lib.mpv_set_option_string(handle, "config", "no");
            lib.mpv_set_option_string(handle, "terminal", "no");
            lib.mpv_set_option_string(handle, "load-scripts", "no");
            int rc = lib.mpv_initialize(handle);
            if (rc < 0) {
                throw new IllegalStateException("mpv_initialize: " + lib.mpv_error_string(rc));
            }
            String v = "";
            try {
                Pointer s = lib.mpv_get_property_string(handle, "mpv-version");
                if (s != null) {
                    v = s.getString(0);
                    lib.mpv_free(s);
                }
            } catch (Throwable ignored) {
            }
            return v == null ? "" : v.trim();
        } finally {
            try {
                lib.mpv_terminate_destroy(handle);
            } catch (Throwable ignored) {
            }
        }
    }

    private static List<String> candidates() {
        boolean windows = os().contains("win");
        boolean mac = os().contains("mac");
        List<String> names = new ArrayList<>();
        if (windows) {
            names.add("libmpv-2.dll");
            names.add("mpv-2.dll");
            names.add("libmpv.dll");
        } else if (mac) {
            names.add("libmpv.dylib");
            names.add("libmpv.2.dylib");
            names.add("libmpv.1.dylib");
        } else {
            names.add("libmpv.so.2");
            names.add("libmpv.so.1");
            names.add("libmpv.so");
        }
        Set<String> out = new LinkedHashSet<>();
        Path home = appHome;
        if (home != null) {
            for (Path dir : List.of(home.resolve("bin"), home.resolve("mpv"), home.resolve("lib"), home)) {
                for (String n : names) {
                    Path p = dir.resolve(n);
                    if (Files.isRegularFile(p)) {
                        out.add(p.toAbsolutePath().toString());
                    }
                }
            }
        }
        if (windows) {
            out.add("C:\\Program Files\\mpv\\libmpv-2.dll");
            out.add("C:\\Program Files (x86)\\mpv\\libmpv-2.dll");
        } else if (mac) {
            out.add("/opt/homebrew/lib/libmpv.dylib");
            out.add("/usr/local/lib/libmpv.dylib");
        } else {
            for (String dir : List.of("/usr/lib/x86_64-linux-gnu", "/usr/lib/aarch64-linux-gnu",
                    "/lib/x86_64-linux-gnu", "/lib/aarch64-linux-gnu", "/usr/lib64", "/usr/lib",
                    "/usr/local/lib", "/lib")) {
                for (String n : names) {
                    Path p = Path.of(dir, n);
                    if (Files.isRegularFile(p)) {
                        out.add(p.toString());
                    }
                }
            }
        }
        // Por último, pelo nome: o sistema resolve pelo caminho padrão de bibliotecas.
        out.addAll(names);
        return new ArrayList<>(out);
    }

    private static String os() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
    }
}
