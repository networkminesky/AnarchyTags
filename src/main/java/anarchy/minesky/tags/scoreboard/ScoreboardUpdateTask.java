package anarchy.minesky.tags.scoreboard;

import anarchy.minesky.tags.AnarchyTags;
import anarchy.minesky.tags.config.ScoreboardConfig;
import anarchy.minesky.tags.hook.TagsPlayerConfig;
import anarchy.minesky.tags.util.FoliaTasks;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Atualização periódica da sidebar.
 *
 * <p>A thread global não lê preferências {@link TagsPlayerConfig} (que recebem
 * {@link Player}); o snapshot e o refresh são feitos na região dona de cada jogador.</p>
 */
public final class ScoreboardUpdateTask {

    private record PrefSnapshot(boolean enabled, Map<String, Boolean> toggles) {}

    private final AnarchyTags plugin;
    private final ScoreboardManager scoreboardManager;
    private final Map<UUID, PrefSnapshot> lastPrefs = new ConcurrentHashMap<>();
    private volatile ScheduledTask task;
    private volatile ScheduledTask prefTask;

    public ScoreboardUpdateTask(AnarchyTags plugin, ScoreboardManager scoreboardManager) {
        this.plugin = plugin;
        this.scoreboardManager = scoreboardManager;
    }

    public void start() {
        stop();
        if (!plugin.isEnabled() || !plugin.config().getScoreboardConfig().isEnabled()) {
            return;
        }
        ScoreboardConfig config = plugin.config().getScoreboardConfig();
        long period = Math.max(20L, config.getUpdateIntervalSeconds() * 20L);
        try {
            task = Bukkit.getGlobalRegionScheduler().runAtFixedRate(plugin, scheduled -> tick(), period, period);
            prefTask = Bukkit.getGlobalRegionScheduler().runAtFixedRate(plugin, scheduled -> tickPreferences(), 40L, 40L);
        } catch (RuntimeException e) {
            stop();
            plugin.getLogger().warning("Não foi possível agendar a scoreboard: " + e.getMessage());
        }
    }

    public void stop() {
        ScheduledTask currentTask = task;
        task = null;
        if (currentTask != null) {
            try {
                currentTask.cancel();
            } catch (RuntimeException ignored) {
                // Scheduler já encerrado.
            }
        }
        ScheduledTask currentPref = prefTask;
        prefTask = null;
        if (currentPref != null) {
            try {
                currentPref.cancel();
            } catch (RuntimeException ignored) {
                // Scheduler já encerrado.
            }
        }
        lastPrefs.clear();
    }

    /** Deve rodar na região dona do jogador. */
    public void seed(Player player) {
        if (player == null) {
            return;
        }
        UUID id = player.getUniqueId();
        lastPrefs.put(id, snapshot(player));
        // Depois do burst de tags/times, um único CREATE. Repetir esse pacote gera "Network protocol error".
        FoliaTasks.runOnEntityDelayed(plugin, player, () -> {
            if (player.isOnline()) {
                scoreboardManager.present(player);
            }
        }, () -> lastPrefs.remove(id), 20L);
    }

    public void forget(Player player) {
        if (player != null) {
            lastPrefs.remove(player.getUniqueId());
        }
    }

    private void tick() {
        if (!plugin.isEnabled()) {
            return;
        }
        if (!plugin.config().getScoreboardConfig().isEnabled()) {
            return;
        }
        for (Player player : Bukkit.getOnlinePlayers()) {
            UUID id = player.getUniqueId();
            FoliaTasks.runOnEntity(plugin, player, () -> {
                lastPrefs.put(id, snapshot(player));
                scoreboardManager.applyNow(player);
            });
        }
        lastPrefs.keySet().removeIf(uuid -> Bukkit.getPlayer(uuid) == null);
    }

    private void tickPreferences() {
        if (!plugin.isEnabled()) {
            return;
        }
        if (!plugin.config().getScoreboardConfig().isEnabled()) {
            return;
        }
        for (Player player : Bukkit.getOnlinePlayers()) {
            UUID id = player.getUniqueId();
            FoliaTasks.runOnEntity(plugin, player, () -> {
                PrefSnapshot current = snapshot(player);
                PrefSnapshot previous = lastPrefs.put(id, current);
                if (previous != null && !previous.equals(current)) {
                    scoreboardManager.applyNow(player);
                }
            });
        }
        lastPrefs.keySet().removeIf(uuid -> Bukkit.getPlayer(uuid) == null);
    }

    /** Deve rodar na região dona do jogador. */
    private PrefSnapshot snapshot(Player player) {
        Map<String, Boolean> toggles = new ConcurrentHashMap<>();
        for (ScoreboardConfig.ToggleLine toggle : plugin.config().getScoreboardConfig().getToggles()) {
            toggles.put(toggle.id(), TagsPlayerConfig.scoreboardToggleEnabled(player, toggle.id(), toggle.defaultEnabled()));
        }
        return new PrefSnapshot(TagsPlayerConfig.scoreboardEnabled(player, true), toggles);
    }
}
