package br.com.palco.api;

import br.com.palco.core.AppSettings;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LocalApiServerTest {
    @Test
    void acceptsBrowserExtensionsAndLocalPrograms() {
        assertTrue(LocalApiServer.isAllowedOrigin(null), "curl e programas locais não mandam Origin");
        assertTrue(LocalApiServer.isAllowedOrigin(""));
        assertTrue(LocalApiServer.isAllowedOrigin("chrome-extension://abcdefghijklmnopabcdefghijklmnop"));
        assertTrue(LocalApiServer.isAllowedOrigin("moz-extension://1234-5678"));
        assertTrue(LocalApiServer.isAllowedOrigin("http://127.0.0.1:47810"));
        assertTrue(LocalApiServer.isAllowedOrigin("http://localhost:8765"));
    }

    @Test
    void rejectsOrdinaryWebPages() {
        assertFalse(LocalApiServer.isAllowedOrigin("https://www.youtube.com"));
        assertFalse(LocalApiServer.isAllowedOrigin("https://exemplo.com"));
        assertFalse(LocalApiServer.isAllowedOrigin("http://192.168.0.10"));
        assertFalse(LocalApiServer.isAllowedOrigin("null"));
    }

    @Test
    void pluginSettingsDefaultToEnabledOnTheStandardPort() {
        AppSettings settings = new AppSettings();
        settings.validate();
        assertTrue(settings.pluginEnabled);
        assertEquals(47810, settings.pluginPort);
        assertEquals(47810, LocalApiServer.DEFAULT_PORT);
    }

    @Test
    void pluginPortIsClampedAndCopied() {
        AppSettings low = new AppSettings();
        low.pluginPort = 80;
        low.validate();
        assertEquals(1024, low.pluginPort);

        AppSettings high = new AppSettings();
        high.pluginPort = 70000;
        high.pluginEnabled = false;
        high.validate();
        assertEquals(65535, high.pluginPort);

        AppSettings copy = high.copy();
        assertEquals(65535, copy.pluginPort);
        assertFalse(copy.pluginEnabled);
    }
}
