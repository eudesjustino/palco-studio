package br.com.palco.media;

public class StreamResolutionException extends RuntimeException {
    public StreamResolutionException(String message) {
        super(message);
    }

    public StreamResolutionException(String message, Throwable cause) {
        super(message, cause);
    }
}
