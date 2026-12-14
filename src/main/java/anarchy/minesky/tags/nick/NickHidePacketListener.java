package anarchy.minesky.tags.nick;

import anarchy.minesky.tags.AnarchyTags;
import anarchy.minesky.tags.nametags.NametagManager;
import anarchy.minesky.tags.sorting.TabOrder;
import com.github.retrooper.packetevents.event.PacketListenerAbstract;
import com.github.retrooper.packetevents.event.PacketListenerPriority;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.protocol.entity.type.EntityType;
import com.github.retrooper.packetevents.protocol.entity.type.EntityTypes;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.GameMode;
import com.github.retrooper.packetevents.protocol.player.TextureProperty;
import com.github.retrooper.packetevents.protocol.player.User;
import com.github.retrooper.packetevents.protocol.player.UserProfile;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerPlayerInfoRemove;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerPlayerInfoUpdate;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSpawnEntity;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSpawnPlayer;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerTeams;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Interceptor de pacotes de saída: substitui a identidade real (GameProfile.name e UUID)
 * pela {@link NickHideManager.FakeIdentity} para todo viewer sem bypass.
 *
 * <p>Pacotes tratados:</p>
 * <ul>
 *     <li>{@code PLAYER_INFO_UPDATE} (ADD_PLAYER / INITIALIZE_CHAT / UPDATE_DISPLAY_NAME /
 *     UPDATE_*): profile -> fakeUuid/fakeName, displayName -> fakeName obfuscated, chat session
 *     limpa, texturas opcionalmente removidas;</li>
 *     <li>{@code PLAYER_INFO_REMOVE}: realUuid -> fakeUuid;</li>
 *     <li>{@code SPAWN_ENTITY} (tipo jogador) e {@code SPAWN_PLAYER}: realUuid -> fakeUuid;</li>
 *     <li>{@code TEAMS}: nomes reais de membros -> fakeName.</li>
 * </ul>
 *
 * <p>O self ({@code viewer == target}) e viewers com bypass nunca são alterados.
 * Nenhum estado de entidade é lido aqui — apenas mapas concorrentes por UUID/nome.</p>
 */
public final class NickHidePacketListener extends PacketListenerAbstract {

    private final AnarchyTags plugin;

    public NickHidePacketListener(AnarchyTags plugin) {
        super(PacketListenerPriority.HIGH);
        this.plugin = plugin;
    }

    @Override
    public void onPacketSend(PacketSendEvent event) {
        if (!plugin.isEnabled() || event.isCancelled()) {
            return;
        }
        NickHideManager nickHide = plugin.getNickHideManager();
        if (nickHide == null) {
            return;
        }
        if (!(event.getPlayer() instanceof Player viewer)) {
            return;
        }
        UUID viewerId = viewer.getUniqueId();
        // Anti-flicker: antes de liberar ADD_PLAYER, envia o SetPlayerTeam do alvo.
        if (event.getPacketType() == PacketType.Play.Server.PLAYER_INFO_UPDATE) {
            ensureTeamsBeforeAdd(event, viewerId);
        }
        if (nickHide.canBypass(viewer)) {
            return;
        }
        PacketTypeCommonAdapter.handle(event, viewerId, nickHide);
    }

    /**
     * Garante que o time do target chegue ao cliente antes do {@code ADD_PLAYER}, para o
     * jogador já nascer na posição correta do Tab sem piscar. Usa apenas mapas concorrentes
     * e o canal Netty do {@link User}.
     */
    private void ensureTeamsBeforeAdd(PacketSendEvent event, UUID viewerId) {
        NametagManager manager = plugin.getNametagManager();
        if (manager == null) {
            return;
        }
        TabOrder tabOrder = manager.tabOrder();
        if (tabOrder == null || !plugin.config().getNametagConfig().isSortingEnabled()) {
            return;
        }
        WrapperPlayServerPlayerInfoUpdate wrapper = new WrapperPlayServerPlayerInfoUpdate(event);
        EnumSet<WrapperPlayServerPlayerInfoUpdate.Action> actions = wrapper.getActions();
        if (actions == null || !actions.contains(WrapperPlayServerPlayerInfoUpdate.Action.ADD_PLAYER)) {
            return;
        }
        List<WrapperPlayServerPlayerInfoUpdate.PlayerInfo> entries = wrapper.getEntries();
        if (entries == null || entries.isEmpty()) {
            return;
        }
        User user = event.getUser();
        if (user == null) {
            return;
        }
        for (WrapperPlayServerPlayerInfoUpdate.PlayerInfo info : entries) {
            if (info == null) {
                continue;
            }
            UUID targetId = info.getProfileId();
            if (targetId == null || viewerId.equals(targetId)) {
                continue;
            }
            tabOrder.ensureTeamBeforeAdd(viewerId, targetId, user);
        }
    }

    /** Isola o switch para manter o onPacketSend legível. */
    private static final class PacketTypeCommonAdapter {

        private PacketTypeCommonAdapter() {}

        static void handle(PacketSendEvent event, UUID viewerId, NickHideManager nickHide) {
            Object type = event.getPacketType();
            if (type == PacketType.Play.Server.PLAYER_INFO_UPDATE) {
                rewritePlayerInfo(event, viewerId, nickHide);
            } else if (type == PacketType.Play.Server.PLAYER_INFO_REMOVE) {
                rewritePlayerInfoRemove(event, viewerId, nickHide);
            } else if (type == PacketType.Play.Server.SPAWN_ENTITY) {
                rewriteSpawnEntity(event, viewerId, nickHide);
            } else if (type == PacketType.Play.Server.SPAWN_PLAYER) {
                rewriteSpawnPlayer(event, viewerId, nickHide);
            } else if (type == PacketType.Play.Server.TEAMS) {
                rewriteTeams(event, viewerId, nickHide);
            }
        }
    }

    private static void rewritePlayerInfo(PacketSendEvent event, UUID viewerId, NickHideManager nickHide) {
        WrapperPlayServerPlayerInfoUpdate wrapper = new WrapperPlayServerPlayerInfoUpdate(event);
        List<WrapperPlayServerPlayerInfoUpdate.PlayerInfo> entries = wrapper.getEntries();
        if (entries == null || entries.isEmpty()) {
            return;
        }
        boolean spoofSkin = pluginConfigSpoofSkin(nickHide);
        EnumSet<WrapperPlayServerPlayerInfoUpdate.Action> actions = wrapper.getActions();
        boolean hasDisplayNameAction = actions != null
                && actions.contains(WrapperPlayServerPlayerInfoUpdate.Action.UPDATE_DISPLAY_NAME);
        List<WrapperPlayServerPlayerInfoUpdate.PlayerInfo> displayUpdates = new ArrayList<>();
        boolean changed = false;
        for (WrapperPlayServerPlayerInfoUpdate.PlayerInfo info : entries) {
            if (info == null) {
                continue;
            }
            UUID profileId = info.getProfileId();
            NickHideManager.FakeIdentity identity = nickHide.identity(profileId);
            if (identity == null || viewerId.equals(identity.realUuid())) {
                continue;
            }
            UserProfile original = info.getGameProfile();
            List<TextureProperty> textures;
            if (spoofSkin) {
                textures = filterOutTextures(original.getTextureProperties());
            } else {
                textures = original.getTextureProperties() == null
                        ? List.of()
                        : new ArrayList<>(original.getTextureProperties());
            }
            UserProfile fake = new UserProfile(identity.fakeUuid(), identity.fakeName(), textures);
            info.setGameProfile(fake);
            info.setDisplayName(nickHide.maskedComponent(identity));
            info.setChatSession(null);
            if (!hasDisplayNameAction) {
                displayUpdates.add(new WrapperPlayServerPlayerInfoUpdate.PlayerInfo(
                        fake, true, 0, GameMode.SURVIVAL, nickHide.maskedComponent(identity), null, 0, true));
            }
            changed = true;
        }
        if (changed) {
            wrapper.setEntries(entries);
            event.markForReEncode(true);
        }
        if (!displayUpdates.isEmpty()) {
            // Garante o nome obfuscado no tab mesmo quando o ADD_PLAYER inicial não traz UPDATE_DISPLAY_NAME.
            try {
                event.getUser().sendPacketSilently(new WrapperPlayServerPlayerInfoUpdate(
                        EnumSet.of(WrapperPlayServerPlayerInfoUpdate.Action.UPDATE_DISPLAY_NAME), displayUpdates));
            } catch (RuntimeException ignored) {
                // Canal fechando.
            }
        }
    }

    private static void rewritePlayerInfoRemove(PacketSendEvent event, UUID viewerId, NickHideManager nickHide) {
        WrapperPlayServerPlayerInfoRemove wrapper = new WrapperPlayServerPlayerInfoRemove(event);
        List<UUID> ids = wrapper.getProfileIds();
        if (ids == null || ids.isEmpty()) {
            return;
        }
        List<UUID> rewritten = new ArrayList<>(ids.size());
        boolean changed = false;
        for (UUID id : ids) {
            NickHideManager.FakeIdentity identity = nickHide.identity(id);
            if (identity != null && !viewerId.equals(identity.realUuid())) {
                rewritten.add(identity.fakeUuid());
                changed = true;
            } else {
                rewritten.add(id);
            }
        }
        if (changed) {
            wrapper.setProfileIds(rewritten);
            event.markForReEncode(true);
        }
    }

    private static void rewriteSpawnEntity(PacketSendEvent event, UUID viewerId, NickHideManager nickHide) {
        WrapperPlayServerSpawnEntity wrapper = new WrapperPlayServerSpawnEntity(event);
        EntityType entityType = wrapper.getEntityType();
        if (entityType == null || (entityType != EntityTypes.PLAYER && entityType != EntityTypes.AVATAR)) {
            return;
        }
        Optional<UUID> uuid = wrapper.getUUID();
        if (uuid == null || uuid.isEmpty()) {
            return;
        }
        NickHideManager.FakeIdentity identity = nickHide.identity(uuid.get());
        if (identity == null || viewerId.equals(identity.realUuid())) {
            return;
        }
        wrapper.setUUID(Optional.of(identity.fakeUuid()));
        event.markForReEncode(true);
    }

    private static void rewriteSpawnPlayer(PacketSendEvent event, UUID viewerId, NickHideManager nickHide) {
        WrapperPlayServerSpawnPlayer wrapper = new WrapperPlayServerSpawnPlayer(event);
        UUID uuid = wrapper.getUUID();
        NickHideManager.FakeIdentity identity = nickHide.identity(uuid);
        if (identity == null || viewerId.equals(identity.realUuid())) {
            return;
        }
        wrapper.setUUID(identity.fakeUuid());
        event.markForReEncode(true);
    }

    private static void rewriteTeams(PacketSendEvent event, UUID viewerId, NickHideManager nickHide) {
        WrapperPlayServerTeams wrapper = new WrapperPlayServerTeams(event);
        Collection<String> players = wrapper.getPlayers();
        if (players == null || players.isEmpty()) {
            return;
        }
        List<String> rewritten = new ArrayList<>(players.size());
        boolean changed = false;
        for (String name : players) {
            NickHideManager.FakeIdentity identity = nickHide.identityByRealName(name);
            if (identity != null && !viewerId.equals(identity.realUuid())) {
                rewritten.add(identity.fakeName());
                changed = true;
            } else {
                rewritten.add(name);
            }
        }
        if (changed) {
            wrapper.setPlayers(rewritten);
            event.markForReEncode(true);
        }
    }

    private static List<TextureProperty> filterOutTextures(List<TextureProperty> properties) {
        if (properties == null || properties.isEmpty()) {
            return List.of();
        }
        List<TextureProperty> filtered = new ArrayList<>(properties.size());
        for (TextureProperty property : properties) {
            if (property == null) {
                continue;
            }
            if ("textures".equalsIgnoreCase(property.getName())) {
                continue;
            }
            filtered.add(property);
        }
        return filtered;
    }

    private static boolean pluginConfigSpoofSkin(NickHideManager nickHide) {
        AnarchyTags plugin = AnarchyTags.getInstance();
        if (plugin == null || plugin.config() == null) {
            return true;
        }
        return plugin.config().getNickHideConfig().isSpoofSkin();
    }
}
