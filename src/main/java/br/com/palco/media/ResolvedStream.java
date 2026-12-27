package br.com.palco.media;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Stream pronto para o VLC. Pode ser remoto (URLs resolvedoras do yt-dlp) ou
 * local (arquivo já baixado, que tem prioridade).
 *
 * <p>{@code totalBytes} é o tamanho do arquivo informado pelo YouTube na
 * própria URL (parâmetro {@code clen}); permite mostrar quanto do vídeo já foi
 * carregado. Zero quando desconhecido (arquivo local ou link sem tamanho).</p>
 *
 * <p>{@code cacheKey} identifica o formato resolvido (vídeo + altura + perfil)
 * para o relay reaproveitar os primeiros bytes que já foram pré-carregados em
 * disco. {@code mediaAlternates}/{@code audioAlternates} são outros endereços
 * para o MESMO formato (outro servidor/contêiner na mesma altura): o relay
 * troca para eles se o principal for recusado, sem trocar de formato.</p>
 *
 * <p>{@code mediaHeaders}/{@code audioHeaders} são os cabeçalhos HTTP que o
 * yt-dlp usou para gerar cada link ({@code http_headers} do formato: User-Agent
 * do cliente do YouTube, Accept-Language, cabeçalhos do cliente etc.). O relay
 * e a pré-carga os repetem ao pedir os bytes ao servidor de vídeo: o googlevideo
 * confere o User-Agent com o cliente que pediu o link e responde 403 quando não
 * bate. Vazio = usar os cabeçalhos padrão de navegador.</p>
 */
public record ResolvedStream(String mediaUrl, String audioUrl, Path localFile, String title, long totalBytes,
                             String cacheKey, List<String> mediaAlternates, List<String> audioAlternates,
                             Map<String, String> mediaHeaders, Map<String, String> audioHeaders) {

    public ResolvedStream {
        mediaAlternates = mediaAlternates == null ? List.of() : List.copyOf(mediaAlternates);
        audioAlternates = audioAlternates == null ? List.of() : List.copyOf(audioAlternates);
        mediaHeaders = sanitize(mediaHeaders);
        audioHeaders = sanitize(audioHeaders);
    }

    /** Construtor de 8 campos (sem cabeçalhos): mantém compatibilidade com quem já usava o record. */
    public ResolvedStream(String mediaUrl, String audioUrl, Path localFile, String title, long totalBytes,
                          String cacheKey, List<String> mediaAlternates, List<String> audioAlternates) {
        this(mediaUrl, audioUrl, localFile, title, totalBytes, cacheKey, mediaAlternates, audioAlternates,
                Map.of(), Map.of());
    }

    /** Construtor das informações básicas (sem chave de pré-carga nem endereços alternativos). */
    public ResolvedStream(String mediaUrl, String audioUrl, Path localFile, String title, long totalBytes) {
        this(mediaUrl, audioUrl, localFile, title, totalBytes, null, List.of(), List.of(), Map.of(), Map.of());
    }

    private static Map<String, String> sanitize(Map<String, String> headers) {
        if (headers == null || headers.isEmpty()) {
            return Map.of();
        }
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : headers.entrySet()) {
            if (e.getKey() == null || e.getKey().isBlank() || e.getValue() == null) {
                continue;
            }
            out.put(e.getKey().trim(), e.getValue());
        }
        return out.isEmpty() ? Map.of() : java.util.Collections.unmodifiableMap(out);
    }

    public boolean local() {
        return localFile != null;
    }

    public boolean hasTotalBytes() {
        return totalBytes > 0;
    }

    /** {@code true} quando o áudio vem numa faixa separada (DASH) e não junto do vídeo. */
    public boolean hasAudio() {
        return audioUrl != null && !audioUrl.isBlank();
    }

    public ResolvedStream withCacheKey(String key) {
        return new ResolvedStream(mediaUrl, audioUrl, localFile, title, totalBytes, key, mediaAlternates,
                audioAlternates, mediaHeaders, audioHeaders);
    }

    public ResolvedStream withAlternates(List<String> media, List<String> audio) {
        return new ResolvedStream(mediaUrl, audioUrl, localFile, title, totalBytes, cacheKey, media, audio,
                mediaHeaders, audioHeaders);
    }

    /** O mesmo stream com os cabeçalhos HTTP informados (vídeo e áudio). */
    public ResolvedStream withHeaders(Map<String, String> media, Map<String, String> audio) {
        return new ResolvedStream(mediaUrl, audioUrl, localFile, title, totalBytes, cacheKey, mediaAlternates,
                audioAlternates, media, audio);
    }

    public static ResolvedStream local(Path file, String title) {
        return new ResolvedStream(null, null, file, title, 0);
    }

    public static ResolvedStream remote(String mediaUrl, String audioUrl, String title) {
        return remote(mediaUrl, audioUrl, title, 0);
    }

    public static ResolvedStream remote(String mediaUrl, String audioUrl, String title, long totalBytes) {
        return new ResolvedStream(mediaUrl, audioUrl, null, title, Math.max(0, totalBytes));
    }
}
