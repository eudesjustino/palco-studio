package br.com.palco.media.engine.mpv;

import com.sun.jna.Library;
import com.sun.jna.Pointer;
import com.sun.jna.ptr.PointerByReference;

/**
 * Ligação JNA mínima com a libmpv (mpv/client.h e mpv/render.h).
 *
 * <p>Só o que o Palco usa: opções/propriedades, comandos, eventos e a
 * renderização por software (BGRA) para dentro de um buffer nosso — o mesmo
 * caminho de quadros do {@link br.com.palco.media.LiveFrames} que o VLC usa.</p>
 *
 * <p>Assinaturas conferidas com o mpv 0.37 (API de cliente 2.x): todas as
 * funções da API de cliente são seguras para chamar de qualquer thread, exceto
 * {@code mpv_wait_event} (uma única thread) e {@code mpv_terminate_destroy}.</p>
 */
public interface MpvLibrary extends Library {

    // ---- ciclo de vida -----------------------------------------------------

    Pointer mpv_create();

    int mpv_initialize(Pointer ctx);

    void mpv_terminate_destroy(Pointer ctx);

    // ---- opções e propriedades ---------------------------------------------

    int mpv_set_option_string(Pointer ctx, String name, String data);

    int mpv_set_property_string(Pointer ctx, String name, String data);

    /** Devolve um texto alocado pelo mpv (liberar com {@link #mpv_free}). */
    Pointer mpv_get_property_string(Pointer ctx, String name);

    void mpv_free(Pointer data);

    int mpv_set_property(Pointer ctx, String name, int format, Pointer data);

    int mpv_get_property(Pointer ctx, String name, int format, Pointer data);

    int mpv_observe_property(Pointer ctx, long replyUserdata, String name, int format);

    int mpv_request_log_messages(Pointer ctx, String minLevel);

    // ---- comandos e eventos -------------------------------------------------

    /** {@code args} é um {@code char**} terminado em NULL (ver {@link com.sun.jna.StringArray}). */
    int mpv_command(Pointer ctx, Pointer args);

    /** Devolve {@code mpv_event*}, válido até a próxima chamada nesta thread. */
    Pointer mpv_wait_event(Pointer ctx, double timeoutSeconds);

    String mpv_error_string(int error);

    long mpv_client_api_version();

    // ---- renderização por software ------------------------------------------

    int mpv_render_context_create(PointerByReference res, Pointer ctx, Pointer params);

    int mpv_render_context_render(Pointer ctx, Pointer params);

    void mpv_render_context_report_swap(Pointer ctx);

    void mpv_render_context_free(Pointer ctx);

    long mpv_render_context_update(Pointer ctx);
}
