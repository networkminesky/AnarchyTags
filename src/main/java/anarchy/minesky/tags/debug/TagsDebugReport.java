package anarchy.minesky.tags.debug;

import anarchy.minesky.tags.AnarchyTags;
import anarchy.minesky.tags.hook.LuckPermsHook;
import anarchy.minesky.tags.hook.VoiceChatBridge;
import anarchy.minesky.tags.messages.MessageManager;
import anarchy.minesky.tags.nametags.Nametag;
import anarchy.minesky.tags.nametags.NametagManager;
import anarchy.minesky.tags.sorting.TabOrder;
import anarchy.minesky.tags.utils.handlers.NametagHandler;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

public final class TagsDebugReport {

    private TagsDebugReport() {}

    public static void send(AnarchyTags plugin, CommandSender sender, Player focus) {
        MessageManager messages = plugin.getMessageManager();
        NametagManager manager = plugin.getNametagManager();
        TabOrder tab = manager.tabOrder();

        int online = Bukkit.getOnlinePlayers().size();
        int nametags = manager.getAll().size();
        int viewerReady = countViewerReady(manager);
        int packetsReady = countPacketsReady(manager);

        messages.send(sender, "debug.title");
        messages.send(sender, "debug.online", "value",
                online + " | nametags=" + nametags
                        + " | viewerReady=" + viewerReady + " | packetsReady=" + packetsReady);

        messages.send(sender, "debug.section.packets");
        messages.send(sender, "debug.packets.total", "value", String.valueOf(PacketMetrics.totalPackets()));
        messages.send(sender, "debug.packets.teams", "value",
                PacketMetrics.teamPackets()
                        + " (enviados=" + PacketMetrics.teamEnsureSentCount()
                        + ", ignorados=" + PacketMetrics.teamEnsureSkippedCount() + ")");
        messages.send(sender, "debug.packets.display", "value",
                "spawn=" + PacketMetrics.displaySpawn()
                        + " meta=" + PacketMetrics.displayMetadata()
                        + " destroy=" + PacketMetrics.displayDestroy()
                        + " mount=" + PacketMetrics.displayMount()
                        + " tp=" + PacketMetrics.displayTeleport());

        messages.send(sender, "debug.packets.voice", "value",
                VoiceChatBridge.debugLine(focus != null ? focus : (sender instanceof Player p ? p : null)));

        messages.send(sender, "debug.section.tab");
        messages.send(sender, "debug.tab.pending", "value", String.valueOf(tab.pendingSize()));
        messages.send(sender, "debug.tab.full-sync", "value",
                tab.fullSyncCount() + " | cache times=" + tab.sortCacheSize());
        messages.send(sender, "debug.tab.active-teams", "value",
                NametagHandler.trackedAssignmentCount()
                        + " (pares viewer→alvo)");

        int activeDisplays = 0;
        int activeViewers = 0;
        for (Nametag tag : manager.getAll()) {
            activeViewers += tag.getViewerCount();
            activeDisplays += tag.getSpawnedViewerCount();
        }
        messages.send(sender, "debug.tags-3d", "value",
                "viewers=" + activeViewers + " | displays=" + activeDisplays);

        if (focus == null && sender instanceof Player p) {
            focus = p;
        }

        if (focus != null) {
            sendPlayerSection(plugin, sender, focus, manager, tab);
        } else {
            messages.send(sender, "debug.section.players");
            for (Player player : Bukkit.getOnlinePlayers()) {
                Nametag tag = manager.get(player);
                String sort = tab.sortTeamFor(player.getUniqueId());
                int weight = LuckPermsHook.effectiveSortWeight(player.getUniqueId());
                int viewers = tag == null ? 0 : tag.getViewerCount();
                messages.send(sender, "debug.player-list.entry",
                        "player", player.getName(),
                        "value", "peso=" + weight + " | viewers=" + viewers + " | time=" + abbreviate(sort, 28));
            }
        }

        messages.send(sender, "debug.tip");
    }

    private static void sendPlayerSection(
            AnarchyTags plugin,
            CommandSender sender,
            Player focus,
            NametagManager manager,
            TabOrder tab
    ) {
        MessageManager messages = plugin.getMessageManager();
        UUID id = focus.getUniqueId();
        messages.send(sender, "debug.player.header", "name", focus.getName());

        messages.send(sender, "debug.player.state", "value",
                "viewerReady=" + manager.isViewerReady(focus)
                        + " | packetsReady=" + manager.isPacketsReady(focus)
                        + " | esconderNick=" + plugin.getNickHideManager().getMode(focus).configId());

        long waitMs = manager.millisUntilPacketsReady(focus);
        if (waitMs > 0) {
            messages.send(sender, "debug.player.packets-in", "value", waitMs + "ms");
        }

        messages.send(sender, "debug.player.luckperms", "value",
                "peso=" + LuckPermsHook.effectiveSortWeight(id)
                        + " | primary=" + LuckPermsHook.primaryGroup(id));

        String sortTeam = tab.sortTeamFor(id);
        messages.send(sender, "debug.player.tab-team", "value",
                sortTeam == null ? messages.string("debug.not-computed") : sortTeam);

        messages.send(sender, "debug.player.voice", "value", VoiceChatBridge.debugLine(focus));

        Nametag own = manager.get(focus);
        if (own == null) {
            messages.send(sender, "debug.player.nametag-missing");
        } else {
            messages.send(sender, "debug.player.tag3d", "value",
                    "viewers=" + own.getViewerCount()
                            + " | spawned=" + own.getSpawnedViewerCount()
                            + " | entityId=" + own.getDisplayEntityId());
        }

        int seeing = NametagHandler.assignmentsForViewer(id);
        int shownTo = NametagHandler.assignmentsForTarget(id);
        messages.send(sender, "debug.player.scoreboard", "value",
                "vê times de " + seeing + " jogadores | outros veem seu time: " + shownTo);

        messages.send(sender, "debug.section.visible");
        List<String> visible = new ArrayList<>();
        for (Nametag tag : manager.getAll()) {
            Player owner = tag.getPlayer();
            if (owner == null || owner.getUniqueId().equals(id)) {
                continue;
            }
            if (tag.isSpawnedForViewer(focus)) {
                visible.add(owner.getName());
            }
        }
        if (visible.isEmpty()) {
            messages.send(sender, "debug.visible.empty");
        } else {
            messages.send(sender, "debug.visible.active", "value", String.join(", ", visible));
        }
    }

    private static int countViewerReady(NametagManager manager) {
        int count = 0;
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (manager.isViewerReady(player)) {
                count++;
            }
        }
        return count;
    }

    private static int countPacketsReady(NametagManager manager) {
        int count = 0;
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (manager.isPacketsReady(player)) {
                count++;
            }
        }
        return count;
    }

    private static String abbreviate(String text, int max) {
        if (text == null) {
            return "-";
        }
        if (text.length() <= max) {
            return text;
        }
        return text.substring(0, max - 3) + "...";
    }
}
