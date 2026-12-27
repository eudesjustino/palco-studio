package br.com.palco.media;

import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** Cópia dos quadros RV32 (BGRA) do VLC para o buffer nativo do LiveFrames. */
class LiveFramesTest {

    private static byte[] bytes(ByteBuffer buffer, int length) {
        byte[] out = new byte[length];
        ByteBuffer copy = buffer.duplicate();
        copy.clear();
        copy.get(out);
        return out;
    }

    @Test
    void copiaQuadroContiguoInteiro() {
        int width = 4;
        int height = 2;
        ByteBuffer src = ByteBuffer.allocateDirect(width * height * 4);
        for (int i = 0; i < src.capacity(); i++) {
            src.put(i, (byte) (i + 1));
        }
        ByteBuffer dst = ByteBuffer.allocateDirect(width * height * 4);
        LiveFrames.copyFrame(src, width, height, width * 4, dst, width * 4);
        assertArrayEquals(bytes(src, src.capacity()), bytes(dst, dst.capacity()));
    }

    @Test
    void ignoraOEnchimentoDoPitchEEscreveLinhasContiguas() {
        int width = 3;
        int height = 2;
        int srcPitch = 16; // 12 bytes de imagem + 4 de enchimento por linha
        ByteBuffer src = ByteBuffer.allocateDirect(srcPitch * height);
        for (int row = 0; row < height; row++) {
            for (int col = 0; col < width * 4; col++) {
                src.put(row * srcPitch + col, (byte) (row * 10 + col));
            }
            for (int pad = width * 4; pad < srcPitch; pad++) {
                src.put(row * srcPitch + pad, (byte) 0x7F); // lixo no enchimento
            }
        }
        ByteBuffer dst = ByteBuffer.allocateDirect(width * height * 4);
        LiveFrames.copyFrame(src, width, height, srcPitch, dst, width * 4);
        byte[] out = bytes(dst, dst.capacity());
        assertEquals(width * height * 4, out.length);
        for (int row = 0; row < height; row++) {
            for (int col = 0; col < width * 4; col++) {
                assertEquals((byte) (row * 10 + col), out[row * width * 4 + col], "linha " + row + " byte " + col);
            }
        }
    }

    @Test
    void copiaSoAAlturaVisivelQuandoOBufferDoVlcEhMaior() {
        // O VLC alinha a altura (ex.: 1080 -> 1090): as linhas extras não vão para a imagem.
        int width = 2;
        int visibleHeight = 2;
        int bufferHeight = 3;
        ByteBuffer src = ByteBuffer.allocateDirect(width * bufferHeight * 4);
        for (int i = 0; i < src.capacity(); i++) {
            src.put(i, (byte) (i + 1));
        }
        ByteBuffer dst = ByteBuffer.allocateDirect(width * visibleHeight * 4);
        LiveFrames.copyFrame(src, width, visibleHeight, width * 4, dst, width * 4);
        byte[] out = bytes(dst, dst.capacity());
        byte[] expected = bytes(src, width * visibleHeight * 4);
        assertArrayEquals(expected, out);
    }

    @Test
    void posicaoDoBufferDeOrigemNaoAtrapalhaACopia() {
        int width = 2;
        int height = 1;
        ByteBuffer src = ByteBuffer.allocateDirect(width * height * 4);
        for (int i = 0; i < src.capacity(); i++) {
            src.put(i, (byte) (i + 1));
        }
        src.position(src.capacity()); // como se o VLC tivesse lido tudo
        ByteBuffer dst = ByteBuffer.allocateDirect(width * height * 4);
        LiveFrames.copyFrame(src, width, height, width * 4, dst, width * 4);
        assertArrayEquals(bytes(src, src.capacity()), bytes(dst, dst.capacity()));
        assertEquals(src.capacity(), src.position(), "a posição do buffer do VLC não é alterada");
    }

    @Test
    void origemMenorQueOEsperadoNaoLancaExcecao() {
        ByteBuffer src = ByteBuffer.allocateDirect(8);
        for (int i = 0; i < 8; i++) {
            src.put(i, (byte) (i + 1));
        }
        ByteBuffer dst = ByteBuffer.allocateDirect(4 * 4 * 4);
        LiveFrames.copyFrame(src, 4, 4, 16, dst, 16);
        byte[] out = bytes(dst, dst.capacity());
        for (int i = 0; i < 8; i++) {
            assertEquals((byte) (i + 1), out[i]);
        }
        for (int i = 8; i < out.length; i++) {
            assertEquals(0, out[i]);
        }
    }
}
