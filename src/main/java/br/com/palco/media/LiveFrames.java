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
 * reprodução ou troca de resolução) um novo conjunto de imagens é criado e
 * publicado.</p>
 *
 * <p><b>Três buffers em rodízio:</b> o JavaFX lê a imagem de forma assíncrona
 * (no Windows, direto na GPU), então o VLC nunca escreve no buffer que está na
 * tela nem no que acabou de ser entregue à interface: cada quadro do VLC vai
 * para o terceiro buffer e só é publicado depois que o anterior saiu da tela.
 * Sem isso, o quadro seguinte sobrescrevia os pixels que o JavaFX ainda estava
 * lendo e o vídeo aparecia "quadriculado" (pedaços de dois quadros misturados).</p>
 *
 * <p>Os métodos públicos são seguros para chamar de qualquer thread; o que
 * mexe em imagem JavaFX é sempre despachado para a thread da interface.</p>
 */
public final class LiveFrames {
    /** 4 bytes por pixel (B, G, R, A). */
    static final int BYTES_PER_PIXEL = 4;
    /** Buffers por quadro: um na tela, um pronto para ir à tela, um recebendo o quadro do VLC. */
    static final int BUFFERS = 3;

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
     * o buffer de trás do quadro atual e agenda a atualização da imagem na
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
        write(source, fmtWidth, fmtHeight, srcPitch, visibleWidth, visibleHeight);
    }

    /**
     * Recebe um quadro já decodificado em BGRA/RV32 sem depender do vlcj (é o
     * caminho usado pelo motor libmpv): {@code sourceWidth x sourceHeight} é o
     * tamanho do buffer de origem, {@code srcPitch} o número de bytes por linha
     * e {@code visibleWidth x visibleHeight} a área que a imagem deve mostrar.
     */
    public void write(ByteBuffer source, int sourceWidth, int sourceHeight, int srcPitch,
                      int visibleWidth, int visibleHeight) {
        if (source == null) {
            return;
        }
        int fmtWidth = sourceWidth;
        int fmtHeight = sourceHeight;
        if (srcPitch <= 0) {
            srcPitch = fmtWidth * BYTES_PER_PIXEL;
        }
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
        }
        frame.write(source, srcPitch);
        frameCount.incrementAndGet();
        scheduleUpdate(frame);
    }

    private void scheduleUpdate(Frame frame) {
        if (!dirtyPending.compareAndSet(false, true)) {
            return;
        }
        runOnFx(() -> {
            dirtyPending.set(false);
            if (current != frame) {
                // A imagem foi limpa (fim do show, erro) ou o vídeo mudou de tamanho.
                return;
            }
            WritableImage next = frame.publish();
            if (next != null) {
                image.set(next);
            }
        });
    }

    /**
     * Apaga a imagem exibida (fim da reprodução, parada do show, erro). O
     * próximo quadro publicado volta a criar as imagens do zero.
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

    /**
     * Rodízio dos buffers de um quadro. O VLC escreve sempre num buffer que
     * não está na tela nem pronto para ir à tela; a interface promove o
     * último quadro pronto. Com três buffers, o buffer que o VLC vai escrever
     * foi exibido há pelo menos dois quadros — o JavaFX já terminou de lê-lo.
     * Não usa JavaFX: pode ser testado sem o toolkit.
     */
    static final class Ring {
        private final int size;
        private int writeIndex;
        private int readyIndex = -1;
        private int displayIndex = -1;

        Ring(int size) {
            if (size < 3) {
                throw new IllegalArgumentException("o rodízio precisa de pelo menos 3 buffers");
            }
            this.size = size;
        }

        /** Buffer onde o próximo quadro será escrito (nunca o exibido nem o pronto). */
        int beginWrite() {
            return writeIndex;
        }

        /** O buffer escrito agora está pronto para exibição; escolhe o próximo para escrita. */
        void endWrite(int slot) {
            readyIndex = slot;
            writeIndex = nextFree();
        }

        /** Promove o quadro pronto a exibido e devolve o índice, ou -1 se não há quadro novo. */
        int takeReady() {
            if (readyIndex < 0 || readyIndex == displayIndex) {
                return -1;
            }
            displayIndex = readyIndex;
            readyIndex = -1;
            if (writeIndex == displayIndex) {
                writeIndex = nextFree();
            }
            return displayIndex;
        }

        int displayIndex() {
            return displayIndex;
        }

        private int nextFree() {
            for (int i = 0; i < size; i++) {
                if (i != readyIndex && i != displayIndex) {
                    return i;
                }
            }
            return writeIndex;
        }
    }

    /** Quadro na memória: três buffers nativos BGRA, cada um com a sua imagem JavaFX. */
    private static final class Frame {
        final int width;
        final int height;
        private final ByteBuffer[] buffers = new ByteBuffer[BUFFERS];
        private final PixelBuffer<ByteBuffer>[] pixelBuffers;
        private final WritableImage[] images;
        private final Ring ring = new Ring(BUFFERS);
        private final Object lock = new Object();

        @SuppressWarnings("unchecked")
        Frame(int width, int height) {
            this.width = width;
            this.height = height;
            this.pixelBuffers = new PixelBuffer[BUFFERS];
            this.images = new WritableImage[BUFFERS];
            for (int i = 0; i < BUFFERS; i++) {
                buffers[i] = ByteBuffer.allocateDirect(width * height * BYTES_PER_PIXEL);
                pixelBuffers[i] = new PixelBuffer<>(width, height, buffers[i], PixelFormat.getByteBgraPreInstance());
                images[i] = new WritableImage(pixelBuffers[i]);
            }
        }

        /** Thread do VLC: copia o quadro para o buffer que não está na tela. */
        void write(ByteBuffer source, int srcPitch) {
            synchronized (lock) {
                int slot = ring.beginWrite();
                copyFrame(source, width, height, srcPitch, buffers[slot], width * BYTES_PER_PIXEL);
                ring.endWrite(slot);
            }
        }

        /** Thread da interface: passa a mostrar o quadro mais recente (null se não há novo). */
        WritableImage publish() {
            synchronized (lock) {
                int slot = ring.takeReady();
                if (slot < 0) {
                    return null;
                }
                try {
                    pixelBuffers[slot].updateBuffer(pb -> null);
                } catch (RuntimeException ignored) {
                }
                return images[slot];
            }
        }
    }
}
