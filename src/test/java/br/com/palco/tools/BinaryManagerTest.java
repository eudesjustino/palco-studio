package br.com.palco.tools;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Gerenciador de binários: pacote do ffmpeg, leitura de versão, pasta e lista de versões publicadas. */
class BinaryManagerTest {

    @Test
    void ffmpegUsaOPacoteDoWindowsOuDoLinux() {
        assertEquals("ffmpeg-release-essentials.zip", BinaryManager.ffmpegAsset("Windows 11", "amd64"));
        assertEquals(BinaryManager.FFMPEG_WINDOWS_URL, BinaryManager.ffmpegUrl("Windows 11", "amd64"));
        assertEquals("ffmpeg-master-latest-linux64-gpl.tar.xz", BinaryManager.ffmpegAsset("Linux", "amd64"));
        assertEquals("ffmpeg-master-latest-linuxarm64-gpl.tar.xz", BinaryManager.ffmpegAsset("Linux", "aarch64"));
        assertEquals(BinaryManager.FFMPEG_BASE + "ffmpeg-master-latest-linuxarm64-gpl.tar.xz",
                BinaryManager.ffmpegUrl("Linux", "aarch64"));
        assertNull(BinaryManager.ffmpegAsset("Mac OS X", "aarch64"));
        assertNull(BinaryManager.ffmpegUrl("Windows 10", "x86"));
    }

    @Test
    void versaoDoFfmpegSaiDaPrimeiraLinhaDoVersion() {
        assertEquals("6.1.1-3ubuntu5", BinaryManager.parseFfmpegVersion(
                "ffmpeg version 6.1.1-3ubuntu5 Copyright (c) 2000-2023 the FFmpeg developers\nbuilt with gcc"));
        assertEquals("N-120394-g1fdb6082b9", BinaryManager.parseFfmpegVersion(
                "ffmpeg version N-120394-g1fdb6082b9 Copyright (c) 2000-2025 the FFmpeg developers"));
        assertEquals("", BinaryManager.parseFfmpegVersion("sem versão aqui"));
        assertEquals("", BinaryManager.parseFfmpegVersion(null));
    }

    @Test
    void pastaDoExecutavelApareceNaTela() {
        assertEquals("/opt/palco/bin", BinaryManager.directoryLabel("/opt/palco/bin/yt-dlp"));
        assertEquals("PATH do sistema (yt-dlp)", BinaryManager.directoryLabel("yt-dlp"));
        assertTrue(BinaryManager.directoryLabel("python3 -m yt_dlp").startsWith("Python"));
        assertEquals("—", BinaryManager.directoryLabel(""));
        assertEquals(Path.of("/opt/palco/bin/yt-dlp"), BinaryManager.fileOf("/opt/palco/bin/yt-dlp"));
        assertNull(BinaryManager.fileOf("yt-dlp"));
        assertNull(BinaryManager.fileOf("python3 -m yt_dlp"));
    }

    @Test
    void resumoMostraVersaoEPasta() {
        BinaryManager.Binary bin = new BinaryManager.Binary(BinaryManager.YTDLP, "yt-dlp", "papel",
                Path.of("/opt/palco/bin/yt-dlp"), "/opt/palco/bin", "2026.12.12", true, "");
        assertEquals("v2026.12.12 em /opt/palco/bin", BinaryManager.summary(bin));
        BinaryManager.Binary ausente = new BinaryManager.Binary(BinaryManager.FFMPEG, "ffmpeg", "papel",
                null, "—", "", false, "não encontrado");
        assertEquals("não encontrado em —", BinaryManager.summary(ausente));
    }

    @Test
    void versoesDoYtDlpEdoQuickJsSaemDasReleasesDoGitHub() {
        String ytDlp = """
                [
                  {"tag_name":"2026.12.12","published_at":"2026-12-13T01:02:03Z","draft":false,"prerelease":false},
                  {"tag_name":"2026.12.06","published_at":"2026-12-06T10:00:00Z","draft":false,"prerelease":false},
                  {"tag_name":"2026.12.20","published_at":"2026-12-20T10:00:00Z","draft":true,"prerelease":false},
                  {"tag_name":"2026.12.25","published_at":"2026-12-25T10:00:00Z","draft":false,"prerelease":true},
                  {"tag_name":"2026.11.23","published_at":"2026-11-23T10:00:00Z","draft":false,"prerelease":false}
                ]
                """;
        List<BinaryManager.VersionOption> versions = BinaryManager.parseTagReleases(ytDlp, 20);
        assertEquals(3, versions.size(), "rascunho e pré-lançamento ficam de fora");
        assertEquals("2026.12.12", versions.get(0).tag());
        assertEquals("v2026.12.12 · 13/12/2026 · última", versions.get(0).label());
        assertTrue(versions.get(0).latest());
        assertEquals("v2026.12.06 · 06/12/2026", versions.get(1).label());
        assertFalse(versions.get(1).latest());
        assertEquals("v2026.11.23 · 23/11/2026", versions.get(2).label());
        assertEquals(2, BinaryManager.parseTagReleases(ytDlp, 2).size(), "respeita o limite");
        assertTrue(BinaryManager.parseTagReleases("não é json", 20).isEmpty());
        assertTrue(BinaryManager.parseTagReleases("{\"message\":\"rate limit\"}", 20).isEmpty());

        String quickJs = """
                [
                  {"tag_name":"v0.19.0","published_at":"2026-12-23T00:00:00Z","draft":false,"prerelease":false},
                  {"tag_name":"v0.18.0","published_at":"2026-11-01T00:00:00Z","draft":false,"prerelease":false}
                ]
                """;
        List<BinaryManager.VersionOption> js = BinaryManager.parseTagReleases(quickJs, 20);
        assertEquals("v0.19.0 · 23/12/2026 · última", js.get(0).label());
        assertEquals("v0.18.0 · 01/11/2026", js.get(1).label(), "a tag já tem o v, não vira vv");
        assertEquals("v0.19.0 · 23/12/2026 · última", js.get(0).toString(), "a lista mostra o rótulo");
    }

    @Test
    void versoesDoFfmpegUsamOPacoteDoSistemaEmCadaBuild() {
        String json = """
                [
                  {"tag_name":"latest","published_at":"2026-12-26T12:00:00Z","draft":false,"prerelease":false,
                   "assets":[{"name":"ffmpeg-master-latest-linuxarm64-gpl-shared.tar.xz"},
                             {"name":"ffmpeg-master-latest-linuxarm64-gpl.tar.xz"},
                             {"name":"ffmpeg-master-latest-win64-gpl.zip"},
                             {"name":"ffmpeg-n8.1-latest-linuxarm64-gpl-8.1.tar.xz"}]},
                  {"tag_name":"autobuild-2026-12-25-12-42","published_at":"2026-12-25T12:42:00Z","draft":false,"prerelease":false,
                   "assets":[{"name":"ffmpeg-N-130772-g8f210b5753-linuxarm64-gpl-shared.tar.xz"},
                             {"name":"ffmpeg-N-130772-g8f210b5753-linuxarm64-gpl.tar.xz"},
                             {"name":"ffmpeg-N-130772-g8f210b5753-win64-gpl.zip"},
                             {"name":"ffmpeg-N-130772-g8f210b5753-win64-gpl-shared.zip"}]},
                  {"tag_name":"autobuild-2026-12-24-14-01","published_at":"2026-12-24T14:01:00Z","draft":false,"prerelease":false,
                   "assets":[{"name":"ffmpeg-N-130659-g2e805fa820-linux64-gpl.tar.xz"},
                             {"name":"ffmpeg-N-130659-g2e805fa820-win64-gpl.zip"}]}
                ]
                """;
        List<BinaryManager.VersionOption> arm = BinaryManager.parseFfmpegReleases(json, "Linux", "aarch64", 10);
        assertEquals(2, arm.size(), "o build sem pacote linuxarm64 fica de fora");
        assertEquals("latest", arm.get(0).tag());
        assertEquals("Última · build de 26/12/2026", arm.get(0).label());
        assertTrue(arm.get(0).latest());
        assertEquals("ffmpeg-master-latest-linuxarm64-gpl.tar.xz", arm.get(0).asset());
        assertEquals("autobuild-2026-12-25-12-42", arm.get(1).tag());
        assertEquals("Build de 25/12/2026 (N-130772)", arm.get(1).label());
        assertEquals("ffmpeg-N-130772-g8f210b5753-linuxarm64-gpl.tar.xz", arm.get(1).asset());
        assertEquals(BinaryManager.FFMPEG_DOWNLOAD
                        + "autobuild-2026-12-25-12-42/ffmpeg-N-130772-g8f210b5753-linuxarm64-gpl.tar.xz",
                arm.get(1).url());

        List<BinaryManager.VersionOption> win = BinaryManager.parseFfmpegReleases(json, "Windows 11", "amd64", 10);
        assertEquals(3, win.size());
        assertEquals("ffmpeg-master-latest-win64-gpl.zip", win.get(0).asset());
        assertEquals("ffmpeg-N-130772-g8f210b5753-win64-gpl.zip", win.get(1).asset(), "nunca o pacote shared");
        assertNotNull(win.get(1).url());
        assertEquals("ffmpeg-N-130659-g2e805fa820-win64-gpl.zip", win.get(2).asset());

        List<BinaryManager.VersionOption> x64 = BinaryManager.parseFfmpegReleases(json, "Linux", "amd64", 10);
        assertEquals(1, x64.size());
        assertEquals("autobuild-2026-12-24-14-01", x64.get(0).tag());
        assertTrue(BinaryManager.parseFfmpegReleases(json, "Mac OS X", "aarch64", 10).isEmpty());
    }

    @Test
    void dataEBuildAparecemNoRotulo() {
        assertEquals("25/12/2026", BinaryManager.dateLabel("2026-12-25T12:42:00Z"));
        assertEquals("", BinaryManager.dateLabel(""));
        assertEquals("", BinaryManager.dateLabel("data estranha"));
        assertEquals("N-130772", BinaryManager.ffmpegBuildLabel("ffmpeg-N-130772-g8f210b5753-linux64-gpl.tar.xz"));
        assertEquals("", BinaryManager.ffmpegBuildLabel("ffmpeg-master-latest-linux64-gpl.tar.xz"));
        assertEquals("", BinaryManager.ffmpegBuildLabel(null));
    }
}
