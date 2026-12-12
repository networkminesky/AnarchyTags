package anarchy.minesky.tags.command;

import anarchy.minesky.tags.AnarchyTags;
import anarchy.minesky.tags.nick.NickHideManager;
import anarchy.minesky.tags.nick.NickHideMode;
import anarchy.minesky.tags.utils.TagChatTheme;
import net.kyori.adventure.text.Component;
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

public final class EsconderNickCommand implements CommandExecutor, TabCompleter {

    private final AnarchyTags plugin;

    public EsconderNickCommand(AnarchyTags plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command, @NotNull String label, @NotNull String[] args) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage(TagChatTheme.danger("Somente jogadores", "Este comando só pode ser usado in-game"));
            return true;
        }

        if (args.length == 0) {
            if (!player.hasPermission(NickHideManager.PERM_OBFUSCATED)) {
                player.sendMessage(TagChatTheme.danger("Sem permissão", "Você não pode ofuscar o nick"));
                return true;
            }
            if (plugin.getNickHideManager().getMode(player) == NickHideMode.FULL_HIDDEN) {
                player.sendMessage(TagChatTheme.warning("Modo invisível", "Desative antes de ofuscar o nick"));
                return true;
            }
            var result = plugin.getNickHideManager().toggleObfuscated(player);
            player.sendMessage(switch (result) {
                case ENABLED -> obfuscatedEnabled(player);
                case DISABLED -> obfuscatedDisabled(player);
                case QUOTA_EXHAUSTED -> TagChatTheme.danger("Tempo esgotado", "Cota diária de nick ofuscado esgotada");
                case FULL_HIDDEN -> TagChatTheme.warning("Modo invisível", "Desative antes de ofuscar o nick");
                case DENIED -> TagChatTheme.danger("Erro", "Não foi possível alterar o nick ofuscado");
            });
            return true;
        }

        String sub = args[0].toLowerCase(Locale.ROOT);
        if (sub.equals("habilitar")) {
            if (!sender.hasPermission(NickHideManager.PERM_INVISIBLE)) {
                player.sendMessage(TagChatTheme.danger("Sem permissão", "Você não pode usar esse modo"));
                return true;
            }
            boolean enabled = plugin.getNickHideManager().toggleNickLine(player);
            player.sendMessage(enabled
                    ? TagChatTheme.positive("Nick na tag", "Linha habilitada")
                    : TagChatTheme.warning("Nick na tag", "Linha desabilitada, prefixo e clã permanecem"));
            return true;
        }

        if (sub.equals("invisivel") || sub.equals("invisible")) {
            Player target = player;
            if (args.length >= 2) {
                if (!player.hasPermission(NickHideManager.PERM_INVISIBLE_OTHERS)) {
                    player.sendMessage(TagChatTheme.danger("Sem permissão", "Você não pode alterar tags de outros"));
                    return true;
                }
                target = Bukkit.getPlayerExact(args[1]);
                if (target == null) {
                    player.sendMessage(TagChatTheme.danger("Jogador não encontrado", "Verifique o nome e tente de novo"));
                    return true;
                }
            } else if (!player.hasPermission(NickHideManager.PERM_INVISIBLE)) {
                player.sendMessage(TagChatTheme.danger("Sem permissão", "Você não pode usar o modo invisível"));
                return true;
            }

            NickHideMode newMode = plugin.getNickHideManager().toggleInvisibleMode(player, target);
            if (newMode == null) {
                player.sendMessage(TagChatTheme.danger("Erro", "Não foi possível alterar o modo invisível"));
                return true;
            }
            boolean hidden = newMode == NickHideMode.FULL_HIDDEN;
            if (target.getUniqueId().equals(player.getUniqueId())) {
                player.sendMessage(hidden
                        ? TagChatTheme.positive("Tag oculta", "Sua nametag foi escondida")
                        : TagChatTheme.warning("Tag visível", "Sua nametag voltou ao normal"));
            } else {
                String name = target.getName();
                player.sendMessage(hidden
                        ? TagChatTheme.lineWithValue("Tag oculta", TagChatTheme.POSITIVE, "Nametag de ", name, " escondida")
                        : TagChatTheme.lineWithValue("Tag visível", TagChatTheme.WARNING, "Nametag de ", name, " restaurada"));
            }
            return true;
        }

        player.sendMessage(TagChatTheme.accent("Uso", "/escondernick | habilitar | invisivel [jogador]"));
        return true;
    }

    @Override
    public @Nullable List<String> onTabComplete(@NotNull CommandSender sender, @NotNull Command command, @NotNull String label, @NotNull String[] args) {
        if (args.length == 1) {
            List<String> options = new ArrayList<>();
            if (sender.hasPermission(NickHideManager.PERM_INVISIBLE)
                    || sender.hasPermission(NickHideManager.PERM_INVISIBLE_OTHERS)) {
                options.add("invisivel");
                options.add("habilitar");
            }
            String prefix = args[0].toLowerCase(Locale.ROOT);
            return options.stream().filter(o -> o.startsWith(prefix)).toList();
        }
        if (args.length == 2 && (args[0].equalsIgnoreCase("invisivel") || args[0].equalsIgnoreCase("invisible"))) {
            if (!sender.hasPermission(NickHideManager.PERM_INVISIBLE_OTHERS)) {
                return List.of();
            }
            String prefix = args[1].toLowerCase(Locale.ROOT);
            return Bukkit.getOnlinePlayers().stream()
                    .map(Player::getName)
                    .filter(n -> n.toLowerCase(Locale.ROOT).startsWith(prefix))
                    .toList();
        }
        return List.of();
    }

    private Component obfuscatedEnabled(Player player) {
        NickHideManager manager = plugin.getNickHideManager();
        if (manager.isUnlimited(player)) {
            return TagChatTheme.positive("Nick ofuscado ativado", "Prefixo e clã ocultos");
        }
        return TagChatTheme.lineWithValue(
                "Nick ofuscado ativado",
                TagChatTheme.POSITIVE,
                "Prefixo e clã ocultos (",
                NickHideManager.formatDuration(manager.remainingMillis(player)),
                ")"
        );
    }

    private Component obfuscatedDisabled(Player player) {
        NickHideManager manager = plugin.getNickHideManager();
        if (manager.isUnlimited(player)) {
            return TagChatTheme.warning("Nick ofuscado desativado", "Skin restaurada");
        }
        return TagChatTheme.lineWithValue(
                "Nick ofuscado desativado",
                TagChatTheme.WARNING,
                "Skin restaurada, restam ",
                NickHideManager.formatDuration(manager.remainingMillis(player)),
                " hoje"
        );
    }
}