package br.com.palco.media;

import javafx.application.Platform;
import javafx.beans.property.ReadOnlyObjectProperty;
import javafx.beans.property.ReadOnlyObjectWrapper;
import javafx.scene.image.PixelBuffer;
import javafx.scene.image.PixelFormat;
import javafx.scene.image.WritableImage;
import uk.co.caprica.vlcj.player.embedded.videosurface.callback.BufferFormat;

import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Quadro único compartilhado: o VLC decodifica o vídeo uma vez só e entrega
 * cada quadro já pronto (RV32, BGRA) ao sink; o sink copia para um buffer
 * nativo e publica uma {@link WritableImage} apoiada em {@link PixelBuffer}.
 *
 * <p>A mesma imagem é desenhada na tela do show e na aba "Ao vivo" — as duas
 * mostram exatamente o mesmo quadro, no mesmo instante, sem um segundo player
 * nem uma segunda decodificação. Quando o vídeo muda de tamanho (início da
 * reprodução ou troca de resolução) uma nova imagem é criada e publicada.</p>
 *
 * <p>Os métodos públicos são seguros para chamar de qualquer thread; o que
 * mexe em imagem JavaFX é sempre despachado para a thread da interface.</p>
 */
public final class LiveFrames {
    /** 4 bytes por pixel (B, G, R, A). */
    static final int BYTES_PER_PIXEL = 4;

    private final ReadOnlyObjectWrapper<WritableImage> image = new ReadOnlyObjectWrapper<>(this, "image", null);
    private final AtomicLong frameCount = new AtomicLong();
    private final AtomicBoolean dirtyPending = new AtomicBoolean();
    private volatile Frame current;

    /** Último quadro publicado (null enquanto nada foi exibido). */
    public ReadOnlyObjectProperty<WritableImage> imageProperty() {
        return image.getReadOnlyProperty();
    }

    public WritableImage image() {
        return image.get();
    }

    /** Quantos quadros o VLC já entregou desde o início do app. */
    public long frameCount() {
        return frameCount.get();
    }

    /**
     * Recebe um quadro do VLC (thread do vout). Copia os pixels visíveis para
     * o buffer nativo do quadro atual e agenda a atualização da imagem na
     * thread da interface (no máximo uma atualização pendente por vez: se a
     * interface estiver ocupada, os quadros intermediários são pulados e a
     * imagem mostra sempre o quadro mais recente).
     */
    public void write(ByteBuffer source, BufferFormat format, int visibleWidth, int visibleHeight) {
        if (source == null || format == null) {
            return;
        }
        int fmtWidth = format.getWidth();
        int fmtHeight = format.getHeight();
        int[] pitches = format.getPitches();
        int srcPitch = pitches != null && pitches.length > 0 && pitches[0] > 0 ? pitches[0] : fmtWidth * BYTES_PER_PIXEL;
        // O VLC alinha o buffer (ex.: 1080 -> 1088/1152 linhas); a imagem mostra
        // só a área visível do vídeo (visibleWidth x visibleHeight).
        int width = visibleWidth > 0 && visibleWidth <= fmtWidth ? visibleWidth : fmtWidth;
        int height = visibleHeight > 0 && visibleHeight <= fmtHeight ? visibleHeight : fmtHeight;
        if (width <= 0 || height <= 0) {
            return;
        }
        Frame frame = current;
        if (frame == null || frame.width != width || frame.height != height) {
            frame = new Frame(width, height);
            current = frame;
            publish(frame);
        }
        copyFrame(source, frame.width, frame.height, srcPitch, frame.buffer, frame.width * BYTES_PER_PIXEL);
        frameCount.incrementAndGet();
        scheduleUpdate(frame);
    }

    private void publish(Frame frame) {
        WritableImage created = frame.image;
        runOnFx(() -> image.set(created));
    }

    private void scheduleUpdate(Frame frame) {
        if (!dirtyPending.compareAndSet(false, true)) {
            return;
        }
        runOnFx(() -> {
            dirtyPending.set(false);
            frame.markDirty();
        });
    }

    /**
     * Apaga a imagem exibida (fim da reprodução, parada do show, erro). O
     * próximo quadro publicado volta a criar a imagem do zero.
     */
    public void clear() {
        if (Platform.isFxApplicationThread()) {
            clearNow();
        } else {
            try {
                Platform.runLater(this::clearNow);
            } catch (IllegalStateException ignored) {
                // Toolkit JavaFX ainda não iniciado (testes).
            }
        }
    }

    private void clearNow() {
        current = null;
        dirtyPending.set(false);
        image.set(null);
    }

    private static void runOnFx(Runnable task) {
        try {
            if (Platform.isFxApplicationThread()) {
                task.run();
            } else {
                Platform.runLater(task);
            }
        } catch (IllegalStateException ignored) {
            // Toolkit JavaFX ainda não iniciado (testes).
        }
    }

    /**
     * Copia a área visível de um quadro RV32 (BGRA, com pitch em bytes) para
     * o buffer de destino (contíguo, {@code width * 4} bytes por linha).
     * Não usa JavaFX: pode ser testado sem o toolkit.
     */
    static void copyFrame(ByteBuffer source, int width, int height, int srcPitch, ByteBuffer destination, int dstPitch) {
        ByteBuffer src = source.duplicate();
        src.clear();
        int rowBytes = width * BYTES_PER_PIXEL;
        if (srcPitch == dstPitch && srcPitch == rowBytes
                && src.capacity() >= rowBytes * height && destination.capacity() >= rowBytes * height) {
            destination.put(0, src, 0, rowBytes * height);
            return;
        }
        for (int row = 0; row < height; row++) {
            int srcOffset = row * srcPitch;
            int dstOffset = row * dstPitch;
            int bytes = Math.min(rowBytes, Math.min(src.capacity() - srcOffset, destination.capacity() - dstOffset));
            if (bytes <= 0) {
                break;
            }
            destination.put(dstOffset, src, srcOffset, bytes);
        }
    }

    /** Quadro na memória: buffer nativo BGRA + imagem JavaFX ligada a ele. */
    private static final class Frame {
        final int width;
        final int height;
        final ByteBuffer buffer;
        final PixelBuffer<ByteBuffer> pixelBuffer;
        final WritableImage image;

        Frame(int width, int height) {
            this.width = width;
            this.height = height;
            this.buffer = ByteBuffer.allocateDirect(width * height * BYTES_PER_PIXEL);
            this.pixelBuffer = new PixelBuffer<>(width, height, buffer, PixelFormat.getByteBgraPreInstance());
            this.image = new WritableImage(pixelBuffer);
        }

        /** Avisa o JavaFX que o buffer mudou (precisa rodar na thread da interface). */
        void markDirty() {
            try {
                pixelBuffer.updateBuffer(pb -> null);
            } catch (RuntimeException ignored) {
            }
        }
    }
}
