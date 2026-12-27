package br.com.palco.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SettingsStoreTest {

    @TempDir
    Path tempDir;

    @Test
    void usaPadroesQuandoArquivoNaoExiste() {
        SettingsStore store = new SettingsStore(tempDir.resolve("settings.json"), new ObjectMapper());
        AppSettings s = store.settings();
        assertEquals(0, s.operatorScreen);
        assertEquals(1, s.showScreen);
        assertTrue(s.operatorMaximized);
        assertTrue(s.showAlwaysOnTop);
        assertFalse(s.autoAdvance);
        assertEquals(20, s.searchLimit);
        assertEquals(1080, s.maxHeight);
        assertEquals(60, s.previewVolume);
        assertEquals(1500, s.fadeOutMs);
        assertEquals(700, s.showStopFadeMs);
    }

    @Test
    void fadeOutConfiguravelNaAdministracao() {
        AppSettings s = new AppSettings();
        s.fadeOutMs = 3000;
        s.showStopFadeMs = 400;
        AppSettings c = s.copy();
        assertEquals(3000, c.fadeOutMs);
        assertEquals(400, c.showStopFadeMs);

        // Fora da faixa: 0 desliga; o máximo é 10 s (fim) e 5 s (encerrar show).
        s.fadeOutMs = -10;
        s.showStopFadeMs = 99_999;
        s.validate();
        assertEquals(0, s.fadeOutMs);
        assertEquals(5_000, s.showStopFadeMs);
        s.fadeOutMs = 99_999;
        s.validate();
        assertEquals(10_000, s.fadeOutMs);
    }

    @Test
    void migraArquivoAntigoDesligandoOAvancoAutomatico() throws Exception {
        Path file = tempDir.resolve("settings.json");
        Files.writeString(file, "{\"operatorScreen\":0,\"showScreen\":1,\"autoAdvance\":true}");
        SettingsStore store = new SettingsStore(file, new ObjectMapper());
        AppSettings s = store.settings();
        assertFalse(s.autoAdvance);
        assertEquals(2, s.settingsRevision);
    }

    @Test
    void salvaERecarregaConfiguracoes() {
        Path file = tempDir.resolve("settings.json");
        ObjectMapper mapper = new ObjectMapper();
        SettingsStore store = new SettingsStore(file, mapper);
        AppSettings s = store.settings();
        s.operatorScreen = 1;
        s.showScreen = 0;
        s.showVolume = 55;
        s.searchLimit = 30;
        s.ytDlpPath = "C:/tools/yt-dlp.exe";
        s.showAlwaysOnTop = false;
        store.save();
        assertTrue(Files.isRegularFile(file));

        SettingsStore reloaded = new SettingsStore(file, mapper);
        assertEquals(1, reloaded.settings().operatorScreen);
        assertEquals(0, reloaded.settings().showScreen);
        assertEquals(55, reloaded.settings().showVolume);
        assertEquals(30, reloaded.settings().searchLimit);
        assertEquals("C:/tools/yt-dlp.exe", reloaded.settings().ytDlpPath);
        assertFalse(reloaded.settings().showAlwaysOnTop);
    }

    @Test
    void validateCorrigeValoresForaDaFaixa() {
        AppSettings s = new AppSettings();
        s.operatorScreen = -2;
        s.showScreen = -1;
        s.showVolume = 250;
        s.previewVolume = -30;
        s.searchLimit = 1;
        s.maxHeight = 333;
        s.ytDlpPath = null;
        s.validate();
        assertEquals(0, s.operatorScreen);
        assertEquals(0, s.showScreen);
        assertEquals(100, s.showVolume);
        assertEquals(0, s.previewVolume);
        assertEquals(4, s.searchLimit);
        assertEquals(1080, s.maxHeight);
        assertEquals("", s.ytDlpPath);

        s.searchLimit = 999;
        s.validate();
        assertEquals(50, s.searchLimit);
    }

    @Test
    void volumeEMudoDoShowEPreviewSaoPersistidos() {
        Path file = tempDir.resolve("settings.json");
        ObjectMapper mapper = new ObjectMapper();
        SettingsStore store = new SettingsStore(file, mapper);
        AppSettings s = store.settings();
        s.showVolume = 35;
        s.showMuted = true;
        s.previewVolume = 42;

        AppSettings copia = s.copy();
        assertTrue(copia.showMuted, "o copy() leva o mudo do show");
        assertEquals(35, copia.showVolume);
        assertEquals(42, copia.previewVolume);
        copia.showMuted = false;
        assertTrue(s.showMuted, "copy() é independente do original");

        store.replace(copia);
        AppSettings recarregado = new SettingsStore(file, mapper).settings();
        assertEquals(35, recarregado.showVolume);
        assertFalse(recarregado.showMuted);
        assertEquals(42, recarregado.previewVolume);
    }

    @Test
    void arquivoCorrompidoNaoImpedeInicializacao() throws Exception {
        Path file = tempDir.resolve("settings.json");
        Files.writeString(file, "{ isso não é json válido");
        SettingsStore store = new SettingsStore(file, new ObjectMapper());
        assertEquals(0, store.settings().operatorScreen);
        assertTrue(store.settings().operatorMaximized);
    }

    @Test
    void imagemDeEsperaDoShowEhPersistidaEPadraoEhTelaPreta() {
        Path file = tempDir.resolve("settings.json");
        ObjectMapper mapper = new ObjectMapper();
        SettingsStore store = new SettingsStore(file, mapper);
        assertEquals("", store.settings().showIdleImage, "padrão: tela preta (sem imagem)");

        AppSettings s = store.settings();
        s.showIdleImage = "  /tmp/espera.png  ";
        AppSettings copia = s.copy();
        assertEquals("  /tmp/espera.png  ", copia.showIdleImage, "o copy() leva a imagem de espera");

        store.replace(s);
        assertEquals("/tmp/espera.png", new SettingsStore(file, mapper).settings().showIdleImage,
                "validate() apara espaços e o arquivo salva o caminho");

        AppSettings semImagem = new AppSettings();
        semImagem.showIdleImage = null;
        semImagem.validate();
        assertEquals("", semImagem.showIdleImage, "null vira vazio (tela preta)");
    }

    @Test
    void replaceValidaESalva() {
        Path file = tempDir.resolve("settings.json");
        SettingsStore store = new SettingsStore(file, new ObjectMapper());
        AppSettings novo = new AppSettings();
        novo.showVolume = 999;
        store.replace(novo);
        assertEquals(100, store.settings().showVolume);
        assertTrue(Files.isRegularFile(file));
    }
}
