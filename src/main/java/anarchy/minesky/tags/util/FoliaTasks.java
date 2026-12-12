package anarchy.minesky.tags.util;

import anarchy.minesky.tags.AnarchyTags;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

public final class FoliaTasks {

    private FoliaTasks() {}

    public static void runAsync(AnarchyTags plugin, Runnable action) {
        if (plugin == null || action == null || !plugin.isEnabled()) {
            return;
        }
        try {
            Bukkit.getAsyncScheduler().runNow(plugin, task -> {
                if (plugin.isEnabled()) {
                    action.run();
                }
            });
        } catch (RuntimeException ignored) {
            // Plugin desabilitando / scheduler encerrado.
        }
    }

    /**
     * Agenda na região dona do jogador sem ler estado dele na thread chamadora.
     * Tasks de entidades removidas são descartadas pelo próprio scheduler.
     */
    public static void runOnEntity(AnarchyTags plugin, Player player, Runnable action) {
        if (plugin == null || player == null || action == null || !plugin.isEnabled()) {
            return;
        }
        try {
            player.getScheduler().run(plugin, task -> {
                if (plugin.isEnabled()) {
                    action.run();
                }
            }, null);
        } catch (RuntimeException ignored) {
            // Jogador removido / plugin desabilitando.
        }
    }

    public static void runOnEntity(AnarchyTags plugin, Player player, Runnable action, Runnable retired) {
        if (plugin == null || player == null || action == null || !plugin.isEnabled()) {
            return;
        }
        try {
            player.getScheduler().run(plugin, task -> {
                if (plugin.isEnabled()) {
                    action.run();
                }
            }, retired);
        } catch (RuntimeException ignored) {
            if (retired != null) {
                retired.run();
            }
        }
    }

    public static void runOnEntityDelayed(AnarchyTags plugin, Player player, Runnable action, long delayTicks) {
        runOnEntityDelayed(plugin, player, action, null, delayTicks);
    }

    public static void runOnEntityDelayed(AnarchyTags plugin, Player player, Runnable action, Runnable retired,
                                          long delayTicks) {
        if (plugin == null || player == null || action == null || !plugin.isEnabled()) {
            return;
        }
        try {
            player.getScheduler().runDelayed(plugin, task -> {
                if (plugin.isEnabled()) {
                    action.run();
                }
            }, retired, delayTicks);
        } catch (RuntimeException ignored) {
            if (retired != null) {
                retired.run();
            }
        }
    }

    /**
     * Versão que devolve a {@link ScheduledTask} para permitir cancelamento/reuso
     * (ex.: debounce de fim de fala no VoiceChatBridge).
     */
    public static ScheduledTask runOnEntityDelayedTask(AnarchyTags plugin, Player player, Runnable action,
                                                       Runnable retired, long delayTicks) {
        if (plugin == null || player == null || action == null || !plugin.isEnabled()) {
            if (retired != null) {
                retired.run();
            }
            return null;
        }
        try {
            return player.getScheduler().runDelayed(plugin, task -> {
                if (plugin.isEnabled()) {
                    action.run();
                }
            }, retired, delayTicks);
        } catch (RuntimeException ignored) {
            if (retired != null) {
                retired.run();
            }
            return null;
        }
    }
}
