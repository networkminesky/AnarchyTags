package anarchy.minesky.tags.utils.handlers;

import anarchy.minesky.tags.debug.PacketMetrics;
import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.wrapper.PacketWrapper;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerTeams;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public final class NametagHandler {

    private record Sent(String team, String name, int hash) {}

    /** viewer -> target -> último time enviado */
    private static final Map<UUID, Map<UUID, Sent>> byViewer = new ConcurrentHashMap<>();
    /** target -> viewer -> último time enviado */
    private static final Map<UUID, Map<UUID, Sent>> byTarget = new ConcurrentHashMap<>();

    private NametagHandler() {}

    public static boolean matches(UUID viewerId, UUID targetId, String team, int hash) {
        Map<UUID, Sent> teams = byViewer.get(viewerId);
        if (teams == null) {
            return false;
        }
        Sent sent = teams.get(targetId);
        return sent != null && sent.team.equals(team) && sent.hash == hash;
    }

    public static boolean ensure(Player target, Player viewer, String team, Component prefix, Component suffix, int hash) {
        if (target == null) {
            return false;
        }
        return ensure(target.getUniqueId(), target.getName(), viewer, team, prefix, suffix, hash);
    }

    /**
     * Variante thread-safe para envio na região do viewer: usa nome/time já cacheados,
     * sem ler estado do target.
     */
    public static boolean ensure(UUID targetId, String targetName, Player viewer, String team,
                                 Component prefix, Component suffix, int hash) {
        if (targetId == null || viewer == null || !viewer.isOnline() || team == null || team.isBlank()) {
            return false;
        }

        UUID viewerId = viewer.getUniqueId();
        Map<UUID, Sent> viewerTeams = byViewer.computeIfAbsent(viewerId, id -> new ConcurrentHashMap<>());
        Sent current = viewerTeams.get(targetId);
        if (current != null && current.team().equals(team) && current.hash() == hash) {
            PacketMetrics.recordTeamEnsureSkipped();
            return false;
        }

        Component safePrefix = prefix == null ? Component.empty() : prefix;
        Component safeSuffix = suffix == null ? Component.empty() : suffix;
        WrapperPlayServerTeams.ScoreBoardTeamInfo info = new WrapperPlayServerTeams.ScoreBoardTeamInfo(
                Component.empty(),
                safePrefix,
                safeSuffix,
                WrapperPlayServerTeams.NameTagVisibility.NEVER,
                WrapperPlayServerTeams.CollisionRule.ALWAYS,
                null,
                WrapperPlayServerTeams.OptionData.NONE
        );

        boolean teamChanged = current == null || !current.team().equals(team);
        boolean nameChanged = current != null && !Objects.equals(current.name(), targetName);
        boolean recreate = teamChanged || nameChanged;

        if (current != null && recreate) {
            send(new WrapperPlayServerTeams(
                    current.team(),
                    WrapperPlayServerTeams.TeamMode.REMOVE,
                    (WrapperPlayServerTeams.ScoreBoardTeamInfo) null
            ), viewer);
        }
        if (recreate) {
            // CREATE adiciona o jogador (pelo nome atual) ao time novo.
            send(new WrapperPlayServerTeams(
                    team,
                    WrapperPlayServerTeams.TeamMode.CREATE,
                    info,
                    targetName == null ? "" : targetName
            ), viewer);
        } else {
            send(new WrapperPlayServerTeams(team, WrapperPlayServerTeams.TeamMode.UPDATE, info), viewer);
        }

        Sent sent = new Sent(team, targetName == null ? "" : targetName, hash);
        viewerTeams.put(targetId, sent);
        byTarget.computeIfAbsent(targetId, id -> new ConcurrentHashMap<>()).put(viewerId, sent);
        PacketMetrics.recordTeamEnsureSent();
        return true;
    }

    public static int trackedAssignmentCount() {
        int total = 0;
        for (Map<UUID, Sent> map : byViewer.values()) {
            total += map.size();
        }
        return total;
    }

    public static int assignmentsForViewer(UUID viewerId) {
        Map<UUID, Sent> map = byViewer.get(viewerId);
        return map == null ? 0 : map.size();
    }

    public static int assignmentsForTarget(UUID targetId) {
        Map<UUID, Sent> map = byTarget.get(targetId);
        return map == null ? 0 : map.size();
    }

    public static void clearTarget(Player target) {
        if (target == null) {
            return;
        }
        UUID targetId = target.getUniqueId();
        Map<UUID, Sent> viewers = byTarget.remove(targetId);
        if (viewers == null || viewers.isEmpty()) {
            return;
        }
        for (Map.Entry<UUID, Sent> entry : viewers.entrySet()) {
            Map<UUID, Sent> viewerTeams = byViewer.get(entry.getKey());
            if (viewerTeams != null) {
                viewerTeams.remove(targetId);
            }
            Player viewer = Bukkit.getPlayer(entry.getKey());
            if (viewer == null) {
                continue;
            }
            send(new WrapperPlayServerTeams(
                    entry.getValue().team(),
                    WrapperPlayServerTeams.TeamMode.REMOVE,
                    (WrapperPlayServerTeams.ScoreBoardTeamInfo) null
            ), viewer);
        }
    }

    public static void clearViewer(Player viewer) {
        if (viewer == null) {
            return;
        }
        UUID viewerId = viewer.getUniqueId();
        Map<UUID, Sent> teams = byViewer.remove(viewerId);
        if (teams == null) {
            return;
        }
        for (UUID targetId : teams.keySet()) {
            Map<UUID, Sent> viewers = byTarget.get(targetId);
            if (viewers == null) {
                continue;
            }
            viewers.remove(viewerId);
            if (viewers.isEmpty()) {
                byTarget.remove(targetId, viewers);
            }
        }
    }

    public static void reset() {
        byViewer.clear();
        byTarget.clear();
    }

    private static void send(PacketWrapper<?> packet, Player viewer) {
        PacketMetrics.recordTeamPacket();
        PacketEvents.getAPI().getPlayerManager().sendPacket(viewer, packet);
    }
}
