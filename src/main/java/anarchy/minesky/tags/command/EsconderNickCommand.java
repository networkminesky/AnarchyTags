package anarchy.minesky.tags.command;

import anarchy.minesky.tags.AnarchyTags;
import anarchy.minesky.tags.messages.MessageManager;
import anarchy.minesky.tags.nick.NickHideManager;
import anarchy.minesky.tags.nick.NickHideMode;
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
        MessageManager messages = plugin.getMessageManager();

        if (!(sender instanceof Player player)) {
            messages.send(sender, "general.player-only");
            return true;
        }

        if (args.length == 0) {
            NickHideManager nickHide = plugin.getNickHideManager();
            if (!nickHide.canUseObfuscated(player)) {
                messages.send(player, "escondernick.no-permission-use");
                return true;
            }
            if (nickHide.getMode(player) == NickHideMode.FULL_HIDDEN) {
                messages.send(player, "escondernick.full-hidden-warning");
                return true;
            }
            var result = nickHide.toggleObfuscated(player);
            switch (result) {
                case ENABLED -> obfuscatedEnabled(player);
                case DISABLED -> obfuscatedDisabled(player);
                case QUOTA_EXHAUSTED -> messages.send(player, "escondernick.quota-exhausted");
                case FULL_HIDDEN -> messages.send(player, "escondernick.full-hidden-warning");
                case DENIED -> messages.send(player, "escondernick.error-change");
            }
            return true;
        }

        String sub = args[0].toLowerCase(Locale.ROOT);
        if (sub.equals("habilitar")) {
            if (!sender.hasPermission(NickHideManager.PERM_INVISIBLE)) {
                messages.send(player, "escondernick.nickline-no-permission");
                return true;
            }
            boolean enabled = plugin.getNickHideManager().toggleNickLine(player);
            messages.send(player, enabled
                    ? "escondernick.nickline-enabled"
                    : "escondernick.nickline-disabled");
            return true;
        }

        if (sub.equals("invisivel") || sub.equals("invisible")) {
            Player target = player;
            if (args.length >= 2) {
                if (!player.hasPermission(NickHideManager.PERM_INVISIBLE_OTHERS)) {
                    messages.send(player, "escondernick.invisible-others-no-permission");
                    return true;
                }
                target = Bukkit.getPlayerExact(args[1]);
                if (target == null) {
                    messages.send(player, "escondernick.target-not-found");
                    return true;
                }
            } else if (!player.hasPermission(NickHideManager.PERM_INVISIBLE)) {
                messages.send(player, "escondernick.invisible-no-permission");
                return true;
            }

            NickHideMode newMode = plugin.getNickHideManager().toggleInvisibleMode(player, target);
            if (newMode == null) {
                messages.send(player, "escondernick.invisible-error");
                return true;
            }
            boolean hidden = newMode == NickHideMode.FULL_HIDDEN;
            if (target.getUniqueId().equals(player.getUniqueId())) {
                messages.send(player, hidden
                        ? "escondernick.invisible-self-hidden"
                        : "escondernick.invisible-self-visible");
            } else {
                String name = plugin.getNickHideManager().displayNameForViewer(player, target.getUniqueId(), target.getName());
                messages.send(player, hidden
                        ? "escondernick.invisible-other-hidden"
                        : "escondernick.invisible-other-visible",
                        "name", name);
            }
            return true;
        }

        messages.send(player, "escondernick.usage");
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

    private void obfuscatedEnabled(Player player) {
        MessageManager messages = plugin.getMessageManager();
        NickHideManager manager = plugin.getNickHideManager();
        NickHideManager.FakeIdentity identity = manager.identity(player.getUniqueId());
        String fakeName = identity == null ? "" : identity.fakeName();
        String detailKey = fakeName.isEmpty()
                ? "escondernick.enabled-detail"
                : "escondernick.enabled-detail-fake";
        String detail = messages.string(detailKey, "fake", fakeName);
        if (manager.isUnlimited(player)) {
            messages.send(player, "escondernick.enabled-unlimited", "detail", detail);
        } else {
            messages.send(player, "escondernick.enabled-timed",
                    "detail", detail,
                    "time", NickHideManager.formatDuration(manager.remainingMillis(player)));
        }
    }

    private void obfuscatedDisabled(Player player) {
        MessageManager messages = plugin.getMessageManager();
        NickHideManager manager = plugin.getNickHideManager();
        if (manager.isUnlimited(player)) {
            messages.send(player, "escondernick.disabled-unlimited");
        } else {
            messages.send(player, "escondernick.disabled-timed",
                    "time", NickHideManager.formatDuration(manager.remainingMillis(player)));
        }
    }
}
