package br.com.palco.media;

import br.com.palco.core.Diag;
import javafx.scene.image.Image;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

/**
 * Imagem de espera da tela do show (Administração → Tela do show): aparece no
 * telão enquanto o vídeo carrega, no lugar da tela preta. Sem imagem
 * configurada (ou com um arquivo que não existe/é inválido) o telão continua
 * preto, como sempre foi.
 */
public final class ShowIdleImage {

    private ShowIdleImage() {
    }

    /**
     * Arquivo da imagem configurada, ou {@code null} quando a tela deve ficar
     * preta (vazio, arquivo inexistente, pasta ou extensão não suportada).
     */
    public static Path fileOf(String configured) {
        if (configured == null || configured.isBlank()) {
            return null;
        }
        Path path;
        try {
            path = Path.of(configured.trim()).toAbsolutePath().normalize();
        } catch (RuntimeException e) {
            return null;
        }
        if (!Files.isRegularFile(path) || !isImageName(path.getFileName().toString())) {
            return null;
        }
        return path;
    }

    /** Extensões que o JavaFX abre (PNG, JPEG, GIF e BMP). */
    public static boolean isImageName(String name) {
        if (name == null) {
            return false;
        }
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.endsWith(".png") || lower.endsWith(".jpg") || lower.endsWith(".jpeg")
                || lower.endsWith(".gif") || lower.endsWith(".bmp");
    }

    /**
     * Carrega a imagem para a tela do show. Devolve {@code null} (tela preta)
     * quando não há imagem configurada ou o arquivo não pôde ser lido.
     */
    public static Image load(String configured) {
        Path file = fileOf(configured);
        if (file == null) {
            if (configured != null && !configured.isBlank()) {
                Diag.log("play", "Imagem de espera do show não encontrada ou não suportada: " + configured
                        + " — a tela do show fica preta enquanto o vídeo carrega");
            }
            return null;
        }
        try {
            Image image = new Image(file.toUri().toString());
            if (image.isError() || image.getWidth() <= 0 || image.getHeight() <= 0) {
                Diag.log("play", "Imagem de espera do show inválida (" + file.getFileName() + "): "
                        + (image.getException() == null ? "formato não reconhecido" : image.getException().getMessage())
                        + " — a tela do show fica preta");
                return null;
            }
            return image;
        } catch (RuntimeException e) {
            Diag.log("play", "Imagem de espera do show não carregou (" + file.getFileName() + "): "
                    + e.getMessage() + " — a tela do show fica preta");
            return null;
        }
    }
}
