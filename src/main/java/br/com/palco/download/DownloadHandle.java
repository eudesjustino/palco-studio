package br.com.palco.download;

import br.com.palco.domain.DownloadProgress;

import java.util.function.Consumer;

public interface DownloadHandle {
    String videoId();

    void addListener(Consumer<DownloadProgress> listener);

    void cancel();

    boolean isDone();
}
