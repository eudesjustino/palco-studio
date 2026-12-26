package br.com.palco.core;

public record ProcessResult(int exitCode, String stdout, String stderr, boolean timedOut, long elapsedMs) {
    public boolean ok() {
        return !timedOut && exitCode == 0;
    }

    public String combinedOutput() {
        String out = stdout == null ? "" : stdout.trim();
        String err = stderr == null ? "" : stderr.trim();
        if (out.isEmpty()) {
            return err;
        }
        if (err.isEmpty()) {
            return out;
        }
        return out + "\n" + err;
    }
}
