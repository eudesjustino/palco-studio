package br.com.palco.ytdlp;

import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DefaultBrowserTest {

    @Test
    void traduzProgIdDoWindows() {
        assertEquals(Optional.of("chrome"), DefaultBrowser.fromProgId("ChromeHTML"));
        assertEquals(Optional.of("edge"), DefaultBrowser.fromProgId("MSEdgeHTM"));
        assertEquals(Optional.of("firefox"), DefaultBrowser.fromProgId("FirefoxURL-308046B0AF4A39CB"));
        assertEquals(Optional.of("brave"), DefaultBrowser.fromProgId("BraveHTML"));
        assertEquals(Optional.of("opera"), DefaultBrowser.fromProgId("OperaStable"));
        assertEquals(Optional.of("vivaldi"), DefaultBrowser.fromProgId("VivaldiHTM"));
        assertTrue(DefaultBrowser.fromProgId("IE.HTTP").isEmpty());
        assertTrue(DefaultBrowser.fromProgId(null).isEmpty());
        assertTrue(DefaultBrowser.fromProgId("").isEmpty());
    }

    @Test
    void traduzArquivoDesktopDoLinux() {
        assertEquals(Optional.of("chrome"), DefaultBrowser.fromDesktopFile("google-chrome.desktop"));
        assertEquals(Optional.of("firefox"), DefaultBrowser.fromDesktopFile("firefox.desktop"));
        assertEquals(Optional.of("firefox"), DefaultBrowser.fromDesktopFile("firefox-esr.desktop"));
        assertEquals(Optional.of("chromium"), DefaultBrowser.fromDesktopFile("chromium-browser.desktop"));
        assertEquals(Optional.of("edge"), DefaultBrowser.fromDesktopFile("microsoft-edge.desktop"));
        assertEquals(Optional.of("brave"), DefaultBrowser.fromDesktopFile("brave-browser.desktop"));
        assertTrue(DefaultBrowser.fromDesktopFile("librewolf.desktop").isEmpty());
        assertTrue(DefaultBrowser.fromDesktopFile(null).isEmpty());
    }
}
