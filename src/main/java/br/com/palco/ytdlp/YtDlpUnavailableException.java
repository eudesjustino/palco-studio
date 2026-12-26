package br.com.palco.ytdlp;

public class YtDlpUnavailableException extends RuntimeException {
    public YtDlpUnavailableException(String message) {
        super(message);
    }

    public YtDlpUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
