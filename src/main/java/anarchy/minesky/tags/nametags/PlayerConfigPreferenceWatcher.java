package anarchy.minesky.tags.nametags;

import anarchy.minesky.tags.AnarchyTags;
import anarchy.minesky.tags.config.NametagConfig;
import anarchy.minesky.tags.hook.TagsPlayerConfig;
import anarchy.minesky.tags.util.FoliaTasks;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Detecta mudanças nas opções do /config (fundo/sombra) e atualiza as tags visíveis sem reload.
 *
 * <p>A thread global só distribui trabalho; a leitura das preferências (que recebe um
 * {@link Player}) acontece sempre na região dona via {@link FoliaTasks#runOnEntity}.</p>
 */
public final class PlayerConfigPreferenceWatcher {

    private record Snapshot(boolean background, boolean shadow) {}

    private final AnarchyTags plugin;
    private final NametagManager nametagManager;
    private final Map<UUID, Snapshot> lastSnapshot = new ConcurrentHashMap<>();
    private volatile ScheduledTask task;

    public PlayerConfigPreferenceWatcher(AnarchyTags plugin, NametagManager nametagManager) {
        this.plugin = plugin;
        this.nametagManager = nametagManager;
    }

    public void start() {
        stop();
        if (!plugin.isEnabled() || !plugin.config().getNametagConfig().isEnabled()) {
            return;
        }
        try {
            task = Bukkit.getGlobalRegionScheduler().runAtFixedRate(plugin, scheduled -> tick(), 40L, 40L);
        } catch (RuntimeException e) {
            task = null;
            plugin.getLogger().warning("Não foi possível agendar o watcher de preferências: " + e.getMessage());
        }
    }

    private void tick() {
        if (!plugin.isEnabled()) {
            return;
        }
        NametagConfig config = plugin.config().getNametagConfig();
        if (!config.isEnabled()) {
            return;
        }
        boolean serverBackground = !"transparent".equalsIgnoreCase(config.getBackground());
        boolean serverShadow = config.hasTextShadow();

        for (Player player : Bukkit.getOnlinePlayers()) {
            UUID id = player.getUniqueId();
            FoliaTasks.runOnEntity(plugin, player, () -> {
                Snapshot current = new Snapshot(
                        TagsPlayerConfig.nametagBackgroundEnabled(player, serverBackground),
                        TagsPlayerConfig.nametagTextShadowEnabled(player, serverShadow)
                );
                Snapshot previous = lastSnapshot.put(id, current);
                if (previous != null && !previous.equals(current)) {
                    nametagManager.refreshViewFor(player);
                }
            });
        }

        lastSnapshot.keySet().removeIf(uuid -> Bukkit.getPlayer(uuid) == null);
    }

    public void stop() {
        ScheduledTask current = task;
        task = null;
        if (current != null) {
            try {
                current.cancel();
            } catch (RuntimeException ignored) {
                // Scheduler já encerrado.
            }
        }
        lastSnapshot.clear();
    }

    /** Deve rodar na região dona. */
    public void seed(Player player) {
        if (player == null) {
            return;
        }
        NametagConfig config = plugin.config().getNametagConfig();
        boolean serverBackground = !"transparent".equalsIgnoreCase(config.getBackground());
        lastSnapshot.put(player.getUniqueId(), new Snapshot(
                TagsPlayerConfig.nametagBackgroundEnabled(player, serverBackground),
                TagsPlayerConfig.nametagTextShadowEnabled(player, config.hasTextShadow())
        ));
    }

    public void forget(Player player) {
        if (player != null) {
            lastSnapshot.remove(player.getUniqueId());
        }
    }
}
