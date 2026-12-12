package anarchy.minesky.tags.nametags;

import anarchy.minesky.tags.AnarchyTags;
import anarchy.minesky.tags.config.NametagConfig;
import anarchy.minesky.tags.util.FoliaTasks;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.Bukkit;

/**
 * Scheduler global das nametags.
 *
 * <p>O tick <b>leve</b> (snapshot, posição/mount, sweep de visibilidade e tab)
 * roda a cada 20 ticks. O refresh de texto (PAPI/MiniMessage) é controlado por
 * {@code nametags.update-interval} e usa orçamento por ciclo.</p>
 *
 * <p>Nenhum {@code Player} é lido na thread global: cada tag executa
 * {@link Nametag#lightTick(int)} / {@link Nametag#refreshTexts(int)} na região dona.</p>
 */
public class NametagScheduler {

    private static final int TICKS = 20;

    private final AnarchyTags plugin;
    private volatile ScheduledTask task;
    private int textCountdownTicks;
    private int sortElapsedTicks;

    public NametagScheduler(AnarchyTags plugin) {
        this.plugin = plugin;
    }

    public void start() {
        stop();
        if (!plugin.isEnabled()) {
            return;
        }
        NametagConfig config = plugin.config().getNametagConfig();
        if (!config.isEnabled()) {
            plugin.getLogger().warning("Nametags desativados na config — scheduler não iniciado.");
            return;
        }

        textCountdownTicks = 0; // primeiro ciclo já atualiza o texto
        sortElapsedTicks = 0;
        try {
            task = Bukkit.getGlobalRegionScheduler().runAtFixedRate(
                    plugin,
                    scheduled -> tick(),
                    TICKS,
                    TICKS
            );
        } catch (RuntimeException e) {
            task = null;
            plugin.getLogger().warning("Não foi possível agendar o scheduler de nametags: " + e.getMessage());
        }
    }

    private void tick() {
        if (!plugin.isEnabled()) {
            return;
        }
        NametagManager manager = plugin.getNametagManager();
        if (manager == null) {
            return;
        }
        NametagConfig config = plugin.config().getNametagConfig();
        int visibilityBudget = Math.max(1, config.getVisibilitySweepBudget());
        int textBudget = Math.max(1, config.getTextRefreshBudget());
        int textIntervalTicks = Math.max(1, config.getUpdateInterval()) * 20;
        boolean refreshText = textCountdownTicks <= 0;

        for (Nametag nametag : manager.getAll()) {
            FoliaTasks.runOnEntity(plugin, nametag.getPlayer(), () -> {
                nametag.lightTick(visibilityBudget);
                if (refreshText) {
                    nametag.refreshTexts(textBudget);
                }
            });
        }

        textCountdownTicks = refreshText ? textIntervalTicks : Math.max(0, textCountdownTicks - TICKS);

        sortElapsedTicks += TICKS;
        int sortInterval = Math.max(60, config.getSortingInterval() * 20);
        if (sortElapsedTicks >= sortInterval) {
            sortElapsedTicks = 0;
            // Rede de segurança; mudanças reais (LuckPerms/join) são instantâneas.
            manager.tabOrder().recomputeChangedAsync();
        }
    }

    public void stop() {
        ScheduledTask current = task;
        task = null;
        if (current != null) {
            try {
                current.cancel();
            } catch (RuntimeException ignored) {
                // Scheduler já encerrado (shutdown).
            }
        }
    }
}
