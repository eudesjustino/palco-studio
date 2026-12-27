package br.com.palco.ytdlp;

import org.junit.jupiter.api.Test;

import java.io.InputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Escolha do arquivo do QuickJS conforme o sistema operacional e a arquitetura. */
class QuickJsAssetTest {

    @Test
    void windowsX64UsaOExe() {
        assertEquals("qjs-windows-x86_64.exe", YtDlp.quickJsAsset("Windows 11", "amd64"));
    }

    @Test
    void linuxUsaOBinarioDaArquitetura() {
        assertEquals("qjs-linux-x86_64", YtDlp.quickJsAsset("Linux", "amd64"));
        assertEquals("qjs-linux-aarch64", YtDlp.quickJsAsset("Linux", "aarch64"));
    }

    @Test
    void macUsaOBinarioDaArquitetura() {
        assertEquals("qjs-darwin-arm64", YtDlp.quickJsAsset("Mac OS X", "aarch64"));
        assertEquals("qjs-darwin-x86_64", YtDlp.quickJsAsset("Mac OS X", "x86_64"));
    }

    @Test
    void sistemaOuArquiteturaDesconhecidosNaoTemArquivo() {
        assertNull(YtDlp.quickJsAsset("Plan9", "amd64"));
        assertNull(YtDlp.quickJsAsset("Windows 10", "x86"));
    }

    @Test
    void quickJsVaiEmbutidoNosPacotesWindowsELinux() throws Exception {
        for (String asset : new String[] {"qjs-windows-x86_64.exe", "qjs-linux-x86_64", "qjs-linux-aarch64"}) {
            try (InputStream in = YtDlp.class.getResourceAsStream("/qjs/" + asset)) {
                assertNotNull(in, "recurso /qjs/" + asset + " deve ir dentro do jar");
                assertTrue(in.readAllBytes().length > 1_000_000, "recurso /qjs/" + asset + " parece incompleto");
            }
        }
        // macOS não está embutido: o app baixa o mesmo arquivo do GitHub quando precisar.
        assertNull(YtDlp.class.getResource("/qjs/qjs-darwin-arm64"));
    }
}
