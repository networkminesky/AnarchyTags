package anarchy.minesky.tags.command;

import anarchy.minesky.tags.AnarchyTags;
import anarchy.minesky.tags.debug.PacketMetrics;
import anarchy.minesky.tags.debug.TagsDebugReport;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public class AnarchyTagsCommand implements CommandExecutor, TabCompleter {

    private final AnarchyTags plugin;

    public AnarchyTagsCommand(AnarchyTags plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command, @NotNull String label, @NotNull String[] args) {
        if (args.length == 0) {
            plugin.getMessageManager().send(sender, "general.info",
                    "version", plugin.getPluginMeta().getVersion(),
                    "label", label);
            return true;
        }

        if (args[0].equalsIgnoreCase("reload")) {
            if (!sender.hasPermission("anarchytags.admin")) {
                plugin.getMessageManager().send(sender, "general.no-permission",
                        "permission", "anarchytags.admin");
                return true;
            }
            boolean ok = plugin.reloadPlugin();
            if (ok) {
                plugin.getMessageManager().send(sender, "general.reload-started");
            } else {
                plugin.getMessageManager().send(sender, "general.reload-failed");
            }
            return true;
        }

        if (args[0].equalsIgnoreCase("debug")) {
            if (!sender.hasPermission("anarchytags.admin")) {
                plugin.getMessageManager().send(sender, "general.no-permission",
                        "permission", "anarchytags.admin");
                return true;
            }
            if (args.length >= 2 && args[1].equalsIgnoreCase("reset")) {
                PacketMetrics.reset();
                plugin.getMessageManager().send(sender, "general.debug-reset");
                return true;
            }
            Player focus = null;
            if (args.length >= 2) {
                focus = Bukkit.getPlayer(args[1]);
                if (focus == null) {
                    plugin.getMessageManager().send(sender, "general.player-not-found",
                            "player", args[1]);
                    return true;
                }
            }
            TagsDebugReport.send(plugin, sender, focus);
            return true;
        }

        plugin.getMessageManager().send(sender, "general.usage-admin", "label", label);
        return true;
    }

    @Override
    public @Nullable List<String> onTabComplete(@NotNull CommandSender sender, @NotNull Command command, @NotNull String label, @NotNull String[] args) {
        if (!sender.hasPermission("anarchytags.admin")) {
            return List.of();
        }
        if (args.length == 1) {
            List<String> options = new ArrayList<>();
            options.add("reload");
            options.add("debug");
            String prefix = args[0].toLowerCase(Locale.ROOT);
            return options.stream().filter(s -> s.startsWith(prefix)).toList();
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("debug")) {
            List<String> options = new ArrayList<>();
            options.add("reset");
            for (Player player : Bukkit.getOnlinePlayers()) {
                options.add(player.getName());
            }
            String prefix = args[1].toLowerCase(Locale.ROOT);
            return options.stream().filter(s -> s.toLowerCase(Locale.ROOT).startsWith(prefix)).toList();
        }
        return List.of();
    }
}
