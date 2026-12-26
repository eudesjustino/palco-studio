package br.com.palco.ui;

public enum ToastType {
    INFO,
    SUCCESS,
    ERROR;

    public String styleClass() {
        return switch (this) {
            case SUCCESS -> "toast-success";
            case ERROR -> "toast-error";
            case INFO -> "toast-info";
        };
    }
}
