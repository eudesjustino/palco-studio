package br.com.palco.domain;

public record ScreenOption(
        int index,
        String label,
        double x,
        double y,
        double width,
        double height,
        boolean primary
) {
}
