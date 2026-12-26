package br.com.palco.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

public final class SettingsStore {
    private final Path file;
    private final ObjectMapper mapper;
    private AppSettings settings;

    public SettingsStore(Path file, ObjectMapper mapper) {
        this.file = file;
        this.mapper = mapper.copy().enable(SerializationFeature.INDENT_OUTPUT);
        this.settings = load();
    }

    private AppSettings load() {
        try {
            if (Files.isRegularFile(file)) {
                AppSettings loaded = mapper.readValue(file.toFile(), AppSettings.class);
                if (loaded != null) {
                    loaded.validate();
                    return loaded;
                }
            }
        } catch (IOException e) {
            System.err.println("[Palco] Não foi possível ler as configurações; usando padrões: " + e.getMessage());
        }
        AppSettings defaults = new AppSettings();
        defaults.validate();
        return defaults;
    }

    public AppSettings settings() {
        return settings;
    }

    public synchronized void replace(AppSettings newSettings) {
        newSettings.validate();
        this.settings = newSettings;
        save();
    }

    public synchronized void save() {
        try {
            Files.createDirectories(file.getParent());
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            mapper.writeValue(tmp.toFile(), settings);
            try {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicNotSupported) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            System.err.println("[Palco] Falha ao salvar configurações: " + e.getMessage());
        }
    }
}
