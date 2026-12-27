package br.com.palco.ytdlp;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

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
}
