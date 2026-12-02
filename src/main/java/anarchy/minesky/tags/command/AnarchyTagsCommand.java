package anarchy.minesky.tags.command;

import anarchy.minesky.tags.AnarchyTags;
import anarchy.minesky.tags.debug.PacketMetrics;
import anarchy.minesky.tags.debug.TagsDebugReport;
import anarchy.minesky.tags.utils.TagChatTheme;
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
            sender.sendMessage(TagChatTheme.lineWithValue(
                    "AnarchyTags",
                    TagChatTheme.ACCENT,
                    "v",
                    plugin.getPluginMeta().getVersion(),
                    " — /" + label + " reload | debug [jogador|reset]"
            ));
            return true;
        }

        if (args[0].equalsIgnoreCase("reload")) {
            if (!sender.hasPermission("anarchytags.admin")) {
                sender.sendMessage(TagChatTheme.danger("Sem permissão", "Requer anarchytags.admin"));
                return true;
            }
            long start = System.currentTimeMillis();
            boolean ok = plugin.reloadPlugin();
            long ms = System.currentTimeMillis() - start;
            if (ok) {
                sender.sendMessage(TagChatTheme.lineWithValue(
                        "Recarregado",
                        TagChatTheme.POSITIVE,
                        "AnarchyTags em ",
                        ms + "ms",
                        ""
                ));
            } else {
                sender.sendMessage(TagChatTheme.danger("Erro ao recarregar", "Veja o console do servidor"));
            }
            return true;
        }

        if (args[0].equalsIgnoreCase("debug")) {
            if (!sender.hasPermission("anarchytags.admin")) {
                sender.sendMessage(TagChatTheme.danger("Sem permissão", "Requer anarchytags.admin"));
                return true;
            }
            if (args.length >= 2 && args[1].equalsIgnoreCase("reset")) {
                PacketMetrics.reset();
                sender.sendMessage(TagChatTheme.positive("Contadores zerados", "Métricas de pacotes reiniciadas"));
                return true;
            }
            Player focus = null;
            if (args.length >= 2) {
                focus = Bukkit.getPlayer(args[1]);
                if (focus == null) {
                    sender.sendMessage(TagChatTheme.lineWithValue(
                            "Jogador não encontrado",
                            TagChatTheme.DANGER,
                            "",
                            args[1],
                            ""
                    ));
                    return true;
                }
            }
            TagsDebugReport.send(plugin, sender, focus);
            return true;
        }

        sender.sendMessage(TagChatTheme.accent("Uso", "/" + label + " reload | debug [jogador|reset]"));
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