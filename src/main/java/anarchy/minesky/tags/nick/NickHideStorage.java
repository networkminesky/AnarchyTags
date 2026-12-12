package anarchy.minesky.tags.nick;

import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.Bukkit;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Persistência de nick-hide com acesso concorrente seguro.
 *
 * <p>Todos os acessos ao {@link YamlConfiguration} passam por {@link #ioLock}. As mutações
 * feitas durante o jogo apenas alteram o YAML em memória e agendam uma gravação com debounce
 * de 1 segundo no {@code AsyncScheduler} do Folia. No shutdown o plugin deve chamar
 * {@link #flushSync()}, que cancela a task pendente e grava em disco de forma síncrona.</p>
 */
final class NickHideStorage {

    private static final long SAVE_DEBOUNCE_SECONDS = 1L;

    private final JavaPlugin plugin;
    private final File dataFolder;
    private final File file;

    private final Object ioLock = new Object();

    /** Acesso sempre sob {@link #ioLock}. */
    private YamlConfiguration yaml;

    /** Gravação agendada (debounce) — cancelada em {@link #flushSync()}. Acesso sob {@link #ioLock}. */
    private ScheduledTask pendingSave;

    /** Há alterações em memória ainda não gravadas. Acesso sob {@link #ioLock}. */
    private boolean dirty;

    /** Quando true, mutações não disparam gravação (usado no shutdown em lote). Acesso sob {@link #ioLock}. */
    private boolean batch;

    NickHideStorage(JavaPlugin plugin) {
        this.plugin = plugin;
        this.dataFolder = plugin.getDataFolder();
        this.file = new File(dataFolder, "nick-hide.yml");
    }

    /** Somente testes unitários (mesmo pacote). */
    NickHideStorage(File dataFolder) {
        this.plugin = null;
        this.dataFolder = dataFolder;
        this.file = new File(dataFolder, "nick-hide.yml");
    }

    void load() {
        synchronized (ioLock) {
            if (!file.exists()) {
                yaml = new YamlConfiguration();
                dirty = false;
                return;
            }
            yaml = YamlConfiguration.loadConfiguration(file);
            dirty = false;
        }
    }

    NickHideMode readMode(UUID playerId) {
        if (playerId == null) {
            return NickHideMode.OFF;
        }
        synchronized (ioLock) {
            if (yaml == null) {
                return NickHideMode.OFF;
            }
            String raw = yaml.getString("players." + playerId + ".mode", null);
            if (raw == null) {
                raw = yaml.getString("players." + playerId, "off");
            }
            return NickHideMode.fromId(raw);
        }
    }

    boolean readNickLineEnabled(UUID playerId) {
        if (playerId == null) {
            return true;
        }
        synchronized (ioLock) {
            if (yaml == null) {
                return true;
            }
            return yaml.getBoolean("players." + playerId + ".nick-line", true);
        }
    }

    void writeMode(UUID playerId, NickHideMode mode) {
        if (playerId == null) {
            return;
        }
        synchronized (ioLock) {
            ensureYamlLocked();
            String base = "players." + playerId;
            if (mode == null || mode == NickHideMode.OFF) {
                yaml.set(base + ".mode", null);
            } else {
                yaml.set(base + ".mode", mode.configId());
            }
            pruneIfEmptyLocked(base);
            queueSaveLocked();
        }
    }

    void writeNickLineEnabled(UUID playerId, boolean enabled) {
        if (playerId == null) {
            return;
        }
        synchronized (ioLock) {
            ensureYamlLocked();
            String base = "players." + playerId;
            if (enabled) {
                yaml.set(base + ".nick-line", null);
            } else {
                yaml.set(base + ".nick-line", false);
            }
            pruneIfEmptyLocked(base);
            queueSaveLocked();
        }
    }

    QuotaSnapshot readQuota(UUID playerId) {
        if (playerId == null) {
            return QuotaSnapshot.empty();
        }
        synchronized (ioLock) {
            if (yaml == null) {
                return QuotaSnapshot.empty();
            }
            String base = "players." + playerId;
            return new QuotaSnapshot(
                    yaml.getString(base + ".quota-day", ""),
                    yaml.getLong(base + ".used-millis", 0L),
                    yaml.getBoolean(base + ".warn-90", false)
            );
        }
    }

    void writeQuota(UUID playerId, QuotaSnapshot snapshot) {
        if (playerId == null) {
            return;
        }
        synchronized (ioLock) {
            ensureYamlLocked();
            String base = "players." + playerId;
            if (snapshot == null || snapshot.isEmpty()) {
                yaml.set(base + ".quota-day", null);
                yaml.set(base + ".used-millis", null);
                yaml.set(base + ".warn-90", null);
            } else {
                yaml.set(base + ".quota-day", snapshot.day());
                yaml.set(base + ".used-millis", snapshot.usedMillis());
                yaml.set(base + ".warn-90", snapshot.warned() ? true : null);
            }
            pruneIfEmptyLocked(base);
            queueSaveLocked();
        }
    }

    /**
     * Suspende gravações individuais para permitir um flush único (shutdown em lote).
     * Deve ser sempre pareado com {@link #flushSync()}.
     */
    void beginBatch() {
        synchronized (ioLock) {
            batch = true;
        }
    }

    /**
     * Cancela a gravação pendente e grava o estado atual em disco de forma síncrona.
     * Obrigatório no {@code onDisable()}: o servidor pode encerrar antes do debounce de 1s.
     */
    void flushSync() {
        synchronized (ioLock) {
            batch = false;
            if (pendingSave != null) {
                pendingSave.cancel();
                pendingSave = null;
            }
            if (dirty) {
                saveNowLocked();
            }
        }
    }

    private void ensureYamlLocked() {
        if (yaml == null) {
            yaml = new YamlConfiguration();
        }
    }

    private void pruneIfEmptyLocked(String base) {
        if (yaml.getConfigurationSection(base) == null) {
            return;
        }
        if (!yaml.contains(base + ".mode")
                && !yaml.contains(base + ".nick-line")
                && !yaml.contains(base + ".quota-day")
                && !yaml.contains(base + ".used-millis")
                && !yaml.contains(base + ".warn-90")) {
            yaml.set(base, null);
        }
    }

    /** Chame sempre sob {@link #ioLock}. */
    private void queueSaveLocked() {
        dirty = true;
        if (batch) {
            return;
        }
        if (plugin == null || !plugin.isEnabled()) {
            saveNowLocked();
            return;
        }
        if (pendingSave != null) {
            return;
        }
        try {
            ScheduledTask task = Bukkit.getAsyncScheduler().runDelayed(
                    plugin,
                    scheduled -> flushPendingSave(),
                    SAVE_DEBOUNCE_SECONDS,
                    TimeUnit.SECONDS
            );
            if (task == null) {
                saveNowLocked();
            } else {
                pendingSave = task;
            }
        } catch (RuntimeException e) {
            // Plugin desabilitando ou scheduler indisponível: grava agora para não perder dados.
            pendingSave = null;
            saveNowLocked();
        }
    }

    private void flushPendingSave() {
        synchronized (ioLock) {
            pendingSave = null;
            if (batch || !dirty) {
                return;
            }
            saveNowLocked();
        }
    }

    /** Chame sempre sob {@link #ioLock}. */
    private void saveNowLocked() {
        if (yaml == null) {
            dirty = false;
            return;
        }
        dirty = false;
        try {
            if (!dataFolder.exists() && !dataFolder.mkdirs() && !dataFolder.exists()) {
                logWarning("Não foi possível criar a pasta de dados para nick-hide.yml");
                return;
            }
            yaml.save(file);
        } catch (IOException e) {
            logWarning("Não foi possível salvar nick-hide.yml: " + e.getMessage());
        }
    }

    private void logWarning(String message) {
        if (plugin != null) {
            plugin.getLogger().warning(message);
        }
    }

    record QuotaSnapshot(String day, long usedMillis, boolean warned) {
        static QuotaSnapshot empty() {
            return new QuotaSnapshot("", 0L, false);
        }

        boolean isEmpty() {
            return (day == null || day.isBlank()) && usedMillis <= 0 && !warned;
        }
    }
}
