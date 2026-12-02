package anarchy.minesky.tags.debug;

import anarchy.minesky.tags.AnarchyTags;
import anarchy.minesky.tags.hook.LuckPermsHook;
import anarchy.minesky.tags.hook.VoiceChatBridge;
import anarchy.minesky.tags.nametags.Nametag;
import anarchy.minesky.tags.nametags.NametagManager;
import anarchy.minesky.tags.sorting.TabOrder;
import anarchy.minesky.tags.utils.TagChatTheme;
import anarchy.minesky.tags.utils.handlers.NametagHandler;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

public final class TagsDebugReport {

    private TagsDebugReport() {}

    public static void send(AnarchyTags plugin, CommandSender sender, Player focus) {
        NametagManager manager = plugin.getNametagManager();
        TabOrder tab = manager.tabOrder();

        int online = Bukkit.getOnlinePlayers().size();
        int nametags = manager.getAll().size();
        int viewerReady = countViewerReady(manager);
        int packetsReady = countPacketsReady(manager);

        sender.sendMessage(TagChatTheme.section("AnarchyTags Debug"));
        sender.sendMessage(TagChatTheme.debugLine("Online", online + " | nametags=" + nametags
                + " | viewerReady=" + viewerReady + " | packetsReady=" + packetsReady));

        sender.sendMessage(TagChatTheme.section("Pacotes"));
        sender.sendMessage(TagChatTheme.debugLine("Total", String.valueOf(PacketMetrics.totalPackets())));
        sender.sendMessage(TagChatTheme.debugLine("Teams", PacketMetrics.teamPackets()
                + " (enviados=" + PacketMetrics.teamEnsureSentCount()
                + ", ignorados=" + PacketMetrics.teamEnsureSkippedCount() + ")"));
        sender.sendMessage(TagChatTheme.debugLine("Display", "spawn=" + PacketMetrics.displaySpawn()
                + " meta=" + PacketMetrics.displayMetadata()
                + " destroy=" + PacketMetrics.displayDestroy()
                + " mount=" + PacketMetrics.displayMount()
                + " tp=" + PacketMetrics.displayTeleport()));

        sender.sendMessage(TagChatTheme.debugLine("Voice chat", VoiceChatBridge.debugLine(focus != null ? focus : (sender instanceof Player p ? p : null))));

        sender.sendMessage(TagChatTheme.section("Tab / sorting"));
        sender.sendMessage(TagChatTheme.debugLine("Fila pending", String.valueOf(tab.pendingSize())));
        sender.sendMessage(TagChatTheme.debugLine("Full sync", tab.fullSyncCount() + " | cache times=" + tab.sortCacheSize()));
        sender.sendMessage(TagChatTheme.debugLine("Times ativos", NametagHandler.trackedAssignmentCount()
                + " (pares viewer→alvo)"));

        int activeDisplays = 0;
        int activeViewers = 0;
        for (Nametag tag : manager.getAll()) {
            activeViewers += tag.getViewerCount();
            activeDisplays += tag.getSpawnedViewerCount();
        }
        sender.sendMessage(TagChatTheme.debugLine("Tags 3D", "viewers=" + activeViewers + " | displays=" + activeDisplays));

        if (focus == null && sender instanceof Player p) {
            focus = p;
        }

        if (focus != null) {
            sendPlayerSection(plugin, sender, focus, manager, tab);
        } else {
            sender.sendMessage(TagChatTheme.section("Jogadores"));
            for (Player player : Bukkit.getOnlinePlayers()) {
                Nametag tag = manager.get(player);
                String sort = tab.sortTeamFor(player.getUniqueId());
                int weight = LuckPermsHook.effectiveSortWeight(player.getUniqueId());
                int viewers = tag == null ? 0 : tag.getViewerCount();
                sender.sendMessage(TagChatTheme.debugLine(
                        player.getName(),
                        "peso=" + weight + " | viewers=" + viewers + " | time=" + abbreviate(sort, 28)
                ));
            }
        }

        sender.sendMessage(TagChatTheme.line("Dica", TagChatTheme.MUTED, "/atags debug reset para zerar contadores"));
    }

    private static void sendPlayerSection(
            AnarchyTags plugin,
            CommandSender sender,
            Player focus,
            NametagManager manager,
            TabOrder tab
    ) {
        UUID id = focus.getUniqueId();
        sender.sendMessage(TagChatTheme.lineWithValue("Jogador", TagChatTheme.ACCENT, "", focus.getName(), ""));

        sender.sendMessage(TagChatTheme.debugLine("Estado",
                "viewerReady=" + manager.isViewerReady(focus)
                        + " | packetsReady=" + manager.isPacketsReady(focus)
                        + " | esconderNick=" + plugin.getNickHideManager().getMode(focus).configId()));

        long waitMs = manager.millisUntilPacketsReady(focus);
        if (waitMs > 0) {
            sender.sendMessage(TagChatTheme.debugLine("Pacotes em", waitMs + "ms"));
        }

        sender.sendMessage(TagChatTheme.debugLine("LuckPerms",
                "peso=" + LuckPermsHook.effectiveSortWeight(id)
                        + " | primary=" + LuckPermsHook.primaryGroup(id)));

        String sortTeam = tab.sortTeamFor(id);
        sender.sendMessage(TagChatTheme.debugLine("Tab team", sortTeam == null ? "(ainda não calculado)" : sortTeam));

        sender.sendMessage(TagChatTheme.debugLine("Voice", VoiceChatBridge.debugLine(focus)));

        Nametag own = manager.get(focus);
        if (own == null) {
            sender.sendMessage(TagChatTheme.debugLine("Nametag", "não registrada"));
        } else {
            sender.sendMessage(TagChatTheme.debugLine("Tag 3D",
                    "viewers=" + own.getViewerCount()
                            + " | spawned=" + own.getSpawnedViewerCount()
                            + " | entityId=" + own.getDisplayEntityId()));
        }

        int seeing = NametagHandler.assignmentsForViewer(id);
        int shownTo = NametagHandler.assignmentsForTarget(id);
        sender.sendMessage(TagChatTheme.debugLine("Scoreboard", "vê times de " + seeing + " jogadores | outros veem seu time: " + shownTo));

        sender.sendMessage(TagChatTheme.section("Tags visíveis"));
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
            sender.sendMessage(TagChatTheme.debugLine("Nenhuma", "—"));
        } else {
            sender.sendMessage(TagChatTheme.debugLine("Ativas", String.join(", ", visible)));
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