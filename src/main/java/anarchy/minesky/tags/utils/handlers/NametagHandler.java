package anarchy.minesky.tags.utils.handlers;

import anarchy.minesky.tags.debug.PacketMetrics;
import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.protocol.ConnectionState;
import com.github.retrooper.packetevents.protocol.player.User;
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
    /** viewer UUID -> User do PacketEvents (canal Netty thread-safe, sem tocar no Player). */
    private static final Map<UUID, User> users = new ConcurrentHashMap<>();
    /** Lock por viewer: serializa envio/registro de times entre region thread e Netty thread. */
    private static final Map<UUID, Object> viewerLocks = new ConcurrentHashMap<>();

    private NametagHandler() {}

    /** Registra o canal do viewer (pode rodar em qualquer thread; chamado na região dona). */
    public static void registerUser(Player viewer) {
        if (viewer == null) {
            return;
        }
        UUID viewerId = viewer.getUniqueId();
        User user = null;
        try {
            user = PacketEvents.getAPI().getPlayerManager().getUser(viewer);
            if (user == null) {
                for (User candidate : PacketEvents.getAPI().getProtocolManager().getUsers()) {
                    if (candidate != null && viewerId.equals(candidate.getUUID())) {
                        user = candidate;
                        break;
                    }
                }
            }
        } catch (RuntimeException ignored) {
            user = null;
        }
        if (user != null) {
            users.put(viewerId, user);
        }
    }

    public static void unregisterUser(UUID viewerId) {
        if (viewerId != null) {
            users.remove(viewerId);
        }
    }

    /** Canal cacheado do viewer, ou {@code null} se ele não estiver conectado/registrado. */
    public static User user(UUID viewerId) {
        return viewerId == null ? null : users.get(viewerId);
    }

    private interface PacketSink {
        void send(PacketWrapper<?> packet);
    }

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
        return ensureInternal(targetId, targetName, viewerId, team, prefix, suffix, hash,
                packet -> PacketEvents.getAPI().getPlayerManager().sendPacket(viewer, packet));
    }

    /**
     * Envio imediato via canal do {@link User} (Netty): não lê estado do {@link Player}
     * nem exige estar na região dona do viewer. Usado no join instantâneo e no anti-flicker
     * do {@code ADD_PLAYER}.
     */
    public static boolean ensureForUser(UUID targetId, String targetName, UUID viewerId, User viewerUser,
                                        String team, Component prefix, Component suffix, int hash) {
        if (targetId == null || viewerId == null || viewerUser == null || team == null || team.isBlank()) {
            return false;
        }
        if (!isPlayState(viewerUser)) {
            return false;
        }
        return ensureInternal(targetId, targetName, viewerId, team, prefix, suffix, hash, packet -> {
            try {
                viewerUser.sendPacketSilently(packet);
            } catch (RuntimeException ignored) {
                // Canal fechando/desconectado.
            }
        });
    }

    /** Só envia quando o encoder/decoder do cliente está em PLAY (evita pacotes em login/config). */
    private static boolean isPlayState(User user) {
        if (user == null) {
            return false;
        }
        try {
            return user.getConnectionState() == ConnectionState.PLAY;
        } catch (IllegalStateException e) {
            return user.getEncoderState() == ConnectionState.PLAY;
        }
    }

    private static boolean ensureInternal(UUID targetId, String targetName, UUID viewerId,
                                          String team, Component prefix, Component suffix, int hash,
                                          PacketSink sink) {
        Object lock = viewerLocks.computeIfAbsent(viewerId, id -> new Object());
        synchronized (lock) {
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
                ), sink);
            }
            if (recreate) {
                // CREATE adiciona o jogador (pelo nome atual) ao time novo.
                send(new WrapperPlayServerTeams(
                        team,
                        WrapperPlayServerTeams.TeamMode.CREATE,
                        info,
                        targetName == null ? "" : targetName
                ), sink);
            } else {
                send(new WrapperPlayServerTeams(team, WrapperPlayServerTeams.TeamMode.UPDATE, info), sink);
            }

            Sent sent = new Sent(team, targetName == null ? "" : targetName, hash);
            viewerTeams.put(targetId, sent);
            byTarget.computeIfAbsent(targetId, id -> new ConcurrentHashMap<>()).put(viewerId, sent);
            PacketMetrics.recordTeamEnsureSent();
            return true;
        }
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
            ), packet -> PacketEvents.getAPI().getPlayerManager().sendPacket(viewer, packet));
        }
    }

    public static void clearViewer(Player viewer) {
        if (viewer == null) {
            return;
        }
        UUID viewerId = viewer.getUniqueId();
        users.remove(viewerId);
        viewerLocks.remove(viewerId);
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
        users.clear();
        viewerLocks.clear();
    }

    private static void send(PacketWrapper<?> packet, PacketSink sink) {
        PacketMetrics.recordTeamPacket();
        sink.send(packet);
    }

    private static void send(PacketWrapper<?> packet, Player viewer) {
        send(packet, p -> PacketEvents.getAPI().getPlayerManager().sendPacket(viewer, p));
    }
}
