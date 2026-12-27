package br.com.palco.media;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Imagem de espera da tela do show: sem configuração (ou com arquivo
 * ausente/inválido) a tela fica preta, que é o padrão; com uma imagem válida o
 * caminho normalizado é devolvido.
 */
class ShowIdleImageTest {

    @TempDir
    Path dir;

    @Test
    void semConfiguracaoFicaTelaPreta() {
        assertNull(ShowIdleImage.fileOf(null));
        assertNull(ShowIdleImage.fileOf(""));
        assertNull(ShowIdleImage.fileOf("   "));
    }

    @Test
    void arquivoInexistenteOuPastaFicaTelaPreta() throws Exception {
        assertNull(ShowIdleImage.fileOf(dir.resolve("nao-existe.png").toString()));
        assertNull(ShowIdleImage.fileOf(dir.toString()));
    }

    @Test
    void extensaoNaoSuportadaFicaTelaPreta() throws Exception {
        Path txt = Files.writeString(dir.resolve("aviso.txt"), "texto");
        assertNull(ShowIdleImage.fileOf(txt.toString()));
    }

    @Test
    void imagemExistenteEhAceitaENormalizada() throws Exception {
        Path png = Files.write(dir.resolve("espera.PNG"), new byte[]{1, 2, 3});
        assertEquals(png.toAbsolutePath().normalize(), ShowIdleImage.fileOf(png.toString()));
        assertEquals(png.toAbsolutePath().normalize(), ShowIdleImage.fileOf("  " + png + "  "));
    }

    @Test
    void extensoesReconhecidas() {
        assertTrue(ShowIdleImage.isImageName("espera.png"));
        assertTrue(ShowIdleImage.isImageName("ESPERA.JPG"));
        assertTrue(ShowIdleImage.isImageName("foto.jpeg"));
        assertTrue(ShowIdleImage.isImageName("anim.gif"));
        assertTrue(ShowIdleImage.isImageName("fundo.bmp"));
        assertFalse(ShowIdleImage.isImageName("espera.webp"));
        assertFalse(ShowIdleImage.isImageName("espera.png.bak"));
        assertFalse(ShowIdleImage.isImageName(null));
    }
}
