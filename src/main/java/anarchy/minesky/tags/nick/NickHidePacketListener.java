package anarchy.minesky.tags.nick;

import anarchy.minesky.tags.AnarchyTags;
import anarchy.minesky.tags.nametags.NametagManager;
import anarchy.minesky.tags.sorting.TabOrder;
import com.github.retrooper.packetevents.event.PacketListenerAbstract;
import com.github.retrooper.packetevents.event.PacketListenerPriority;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.protocol.entity.type.EntityType;
import com.github.retrooper.packetevents.protocol.entity.type.EntityTypes;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.GameMode;
import com.github.retrooper.packetevents.protocol.player.TextureProperty;
import com.github.retrooper.packetevents.protocol.player.User;
import com.github.retrooper.packetevents.protocol.player.UserProfile;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientTabComplete;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerDeathCombatEvent;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerDisguisedChat;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerPlayerInfoRemove;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerPlayerInfoUpdate;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSpawnEntity;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSpawnPlayer;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSystemChatMessage;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerTabComplete;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerTeams;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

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

    private static final int MAX_TAB_TOKENS = 16;

    private final AnarchyTags plugin;
    /** viewerId -> transactionId -> último token digitado no TAB_COMPLETE. */
    private final Map<UUID, LinkedHashMap<Integer, String>> lastTabTokens = new ConcurrentHashMap<>();

    public NickHidePacketListener(AnarchyTags plugin) {
        super(PacketListenerPriority.HIGH);
        this.plugin = plugin;
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (!plugin.isEnabled() || event.isCancelled()) {
            return;
        }
        if (event.getPacketType() != PacketType.Play.Client.TAB_COMPLETE) {
            return;
        }
        if (!(event.getPlayer() instanceof Player viewer)) {
            return;
        }
        try {
            WrapperPlayClientTabComplete wrapper = new WrapperPlayClientTabComplete(event);
            int transactionId = wrapper.getTransactionId().orElse(0);
            rememberTabToken(viewer.getUniqueId(), transactionId, lastToken(wrapper.getText()));
        } catch (RuntimeException ignored) {
            // Pacote malformado/versão diferente.
        }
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
        if (event.getPacketType() == PacketType.Play.Server.TAB_COMPLETE) {
            rewriteTabComplete(event, viewerId, nickHide);
            return;
        }
        PacketTypeCommonAdapter.handle(event, viewerId, nickHide);
    }

    /** Limpa o cache de tokens de tab-complete do viewer (chamado no quit). */
    public void clearPlayer(UUID viewerId) {
        if (viewerId != null) {
            lastTabTokens.remove(viewerId);
        }
    }

    private void rememberTabToken(UUID viewerId, int transactionId, String token) {
        if (viewerId == null) {
            return;
        }
        LinkedHashMap<Integer, String> tokens = lastTabTokens.computeIfAbsent(viewerId, id -> new LinkedHashMap<>());
        synchronized (tokens) {
            tokens.put(transactionId, token == null ? "" : token);
            while (tokens.size() > MAX_TAB_TOKENS) {
                var iterator = tokens.entrySet().iterator();
                if (!iterator.hasNext()) {
                    break;
                }
                iterator.next();
                iterator.remove();
            }
        }
    }

    private String tabTokenFor(UUID viewerId, Integer transactionId) {
        LinkedHashMap<Integer, String> tokens = lastTabTokens.get(viewerId);
        if (tokens == null) {
            return null;
        }
        synchronized (tokens) {
            return tokens.get(transactionId == null ? 0 : transactionId);
        }
    }

    private static String lastToken(String text) {
        if (text == null) {
            return "";
        }
        int lastSpace = text.lastIndexOf(' ');
        return lastSpace < 0 ? text : text.substring(lastSpace + 1);
    }

    private void rewriteTabComplete(PacketSendEvent event, UUID viewerId, NickHideManager nickHide) {
        WrapperPlayServerTabComplete wrapper = new WrapperPlayServerTabComplete(event);
        List<WrapperPlayServerTabComplete.CommandMatch> matches = wrapper.getCommandMatches();
        if (matches == null || matches.isEmpty()) {
            return;
        }
        Integer transactionId = wrapper.getTransactionId().orElse(null);
        String token = tabTokenFor(viewerId, transactionId);
        String tokenLower = token == null ? "" : token.toLowerCase(Locale.ROOT);
        List<WrapperPlayServerTabComplete.CommandMatch> rewritten = new ArrayList<>(matches.size());
        Set<String> present = new HashSet<>();
        boolean changed = false;
        for (WrapperPlayServerTabComplete.CommandMatch match : matches) {
            if (match == null) {
                continue;
            }
            String suggestion = match.getText();
            NickHideManager.FakeIdentity identity = nickHide.identityByRealNameIgnoreCase(suggestion);
            if (identity == null || viewerId.equals(identity.realUuid())) {
                rewritten.add(match);
                if (suggestion != null) {
                    present.add(suggestion.toLowerCase(Locale.ROOT));
                }
                continue;
            }
            changed = true;
            String fakeName = identity.fakeName();
            String fakeLower = fakeName.toLowerCase(Locale.ROOT);
            boolean safeToAdd = tokenLower.isEmpty() || fakeLower.startsWith(tokenLower);
            if (safeToAdd && present.add(fakeLower)) {
                rewritten.add(new WrapperPlayServerTabComplete.CommandMatch(fakeName, null));
            }
        }
        if (changed) {
            wrapper.setCommandMatches(rewritten);
            event.markForReEncode(true);
        }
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
            } else if (type == PacketType.Play.Server.SYSTEM_CHAT_MESSAGE) {
                rewriteSystemChat(event, viewerId, nickHide);
            } else if (type == PacketType.Play.Server.DISGUISED_CHAT) {
                rewriteDisguisedChat(event, viewerId, nickHide);
            } else if (type == PacketType.Play.Server.DEATH_COMBAT_EVENT) {
                rewriteDeathCombat(event, viewerId, nickHide);
            }
        }
    }

    /** Chat do servidor (mensagens de morte, join/quit, AnarchyCore, etc.) por viewer. */
    private static void rewriteSystemChat(PacketSendEvent event, UUID viewerId, NickHideManager nickHide) {
        WrapperPlayServerSystemChatMessage wrapper = new WrapperPlayServerSystemChatMessage(event);
        Component original = wrapper.getMessage();
        if (original == null) {
            return;
        }
        Component masked = nickHide.maskHiddenNames(original, viewerId);
        if (masked != null && !masked.equals(original)) {
            wrapper.setMessage(masked);
            event.markForReEncode(true);
        }
    }

    /** Chat "disfarçado" (1.19+), incluindo o componente de formato do chat type. */
    private static void rewriteDisguisedChat(PacketSendEvent event, UUID viewerId, NickHideManager nickHide) {
        WrapperPlayServerDisguisedChat wrapper = new WrapperPlayServerDisguisedChat(event);
        boolean changed = false;
        Component message = wrapper.getMessage();
        if (message != null) {
            Component masked = nickHide.maskHiddenNames(message, viewerId);
            if (masked != null && !masked.equals(message)) {
                wrapper.setMessage(masked);
                changed = true;
            }
        }
        var bound = wrapper.getChatFormatting();
        if (bound != null) {
            Component name = bound.getName();
            if (name != null) {
                Component maskedName = nickHide.maskHiddenNames(name, viewerId);
                if (maskedName != null && !maskedName.equals(name)) {
                    bound.setName(maskedName);
                    changed = true;
                }
            }
            Component targetName = bound.getTargetName();
            if (targetName != null) {
                Component maskedTarget = nickHide.maskHiddenNames(targetName, viewerId);
                if (maskedTarget != null && !maskedTarget.equals(targetName)) {
                    bound.setTargetName(maskedTarget);
                    changed = true;
                }
            }
        }
        if (changed) {
            event.markForReEncode(true);
        }
    }

    /** Mensagem exibida na tela de morte do jogador (PlayerCombatKill). */
    private static void rewriteDeathCombat(PacketSendEvent event, UUID viewerId, NickHideManager nickHide) {
        WrapperPlayServerDeathCombatEvent wrapper = new WrapperPlayServerDeathCombatEvent(event);
        Component original = wrapper.getDeathMessage();
        if (original == null) {
            return;
        }
        Component masked = nickHide.maskHiddenNames(original, viewerId);
        if (masked != null && !masked.equals(original)) {
            wrapper.setDeathMessage(masked);
            event.markForReEncode(true);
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
