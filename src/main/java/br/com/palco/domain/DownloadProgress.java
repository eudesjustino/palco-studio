package br.com.palco.domain;

public record DownloadProgress(
        String videoId,
        Stage stage,
        double percent,
        String speed,
        String eta,
        String message
) {
    public enum Stage {
        PREPARING,
        DOWNLOADING,
        MERGING,
        DONE,
        ERROR,
        CANCELLED
    }

    public static DownloadProgress preparing(String videoId) {
        return new DownloadProgress(videoId, Stage.PREPARING, 0, "", "", "Preparando download...");
    }

    public static DownloadProgress error(String videoId, String message) {
        return new DownloadProgress(videoId, Stage.ERROR, 0, "", "", message);
    }

    public static DownloadProgress cancelled(String videoId) {
        return new DownloadProgress(videoId, Stage.CANCELLED, 0, "", "", "Download cancelado.");
    }
}
