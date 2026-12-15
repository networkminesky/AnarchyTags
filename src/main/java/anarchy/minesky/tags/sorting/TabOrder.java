package anarchy.minesky.tags.sorting;

import anarchy.minesky.tags.AnarchyTags;
import anarchy.minesky.tags.config.NametagConfig;
import anarchy.minesky.tags.debug.PacketMetrics;
import anarchy.minesky.tags.hook.LuckPermsHook;
import anarchy.minesky.tags.nametags.NametagManager;
import anarchy.minesky.tags.nick.NickHideManager;
import anarchy.minesky.tags.nick.NickHideMode;
import anarchy.minesky.tags.util.FoliaTasks;
import anarchy.minesky.tags.utils.ComponentUtils;
import anarchy.minesky.tags.utils.handlers.NametagHandler;
import anarchy.minesky.tags.utils.helpers.PlaceholderHelper;
import com.github.retrooper.packetevents.protocol.player.User;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Ordem do tab via scoreboard teams. Nomes de time limitados a 16 caracteres (protocolo Minecraft).
 *
 * <p>Layout do nome do time (16 chars):</p>
 * <pre>
 *   [ordem: 11 chars][único: 5 chars]
 *   ordem = peso (4 chars base36, zero-padded) ou grupos (2 dígitos) + nome (até 7 chars)
 * </pre>
 *
 * <p>Regras de thread:</p>
 * <ul>
 *     <li>O dreno roda na thread global a cada 2 ticks e <b>não</b> lê estado de {@code Player}
 *     nem chama PAPI.</li>
 *     <li>Prefixos/sufixos são resolvidos na região dona do <b>target</b> e ficam em
 *     {@link #teamEntries} (mapa concorrente).</li>
 *     <li>O pacote de time é enviado na região dona do <b>viewer</b>, em lote, usando nome/time/
 *     prefixo já cacheados.</li>
 *     <li>Placeholders relacionais ({@code %rel_...%}) são a única exceção: o PAPI exige os
 *     dois {@code Player}. Nesse caso a resolução ocorre na região do viewer (mesma região do
 *     envio) e o target é tocado apenas pela expansão relacional.</li>
 * </ul>
 */
public final class TabOrder {

    private static final int TEAM_MAX = 16;
    /** Peso em base36 de largura fixa (ordem lexicográfica = ordem numérica). */
    private static final int WEIGHT_WIDTH = 4;
    /** Segmento de ordenação (peso/grupos + nome). O nome usa todo o espaço restante. */
    private static final int ORDER_WIDTH = 11;
    private static final int UNIQUE_SUFFIX = TEAM_MAX - ORDER_WIDTH;
    private static final Component EMPTY = Component.empty();

    /** Dreno dedicado: 2 ticks (100 ms). Custo zero quando a fila está vazia. */
    private static final long DRAIN_PERIOD_TICKS = 2L;

    private final AnarchyTags plugin;
    private final ConcurrentHashMap<UUID, String> sortTeams = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, TeamEntry> teamEntries = new ConcurrentHashMap<>();
    /** Jogadores online (UUID) para leitura segura de qualquer thread no Folia. */
    private final Set<UUID> onlineIds = ConcurrentHashMap.newKeySet();
    private final ConcurrentLinkedQueue<Pair> pending = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<UUID> changedTargets = new ConcurrentLinkedQueue<>();
    private volatile ScheduledTask drainTask;

    public TabOrder(AnarchyTags plugin) {
        this.plugin = plugin;
    }

    public void start() {
        stop();
        if (!plugin.isEnabled() || !plugin.config().getNametagConfig().isSortingEnabled()) {
            return;
        }
        try {
            drainTask = Bukkit.getGlobalRegionScheduler().runAtFixedRate(
                    plugin,
                    scheduled -> drain(),
                    1L,
                    DRAIN_PERIOD_TICKS
            );
        } catch (RuntimeException e) {
            drainTask = null;
            plugin.getLogger().warning("Não foi possível agendar o dreno do TabOrder: " + e.getMessage());
        }
        // Registra o canal (User) dos jogadores já online (load/reload): sem isso o join
        // imediato não teria como enviar pacotes por canal de forma thread-safe.
        for (Player player : Bukkit.getOnlinePlayers()) {
            FoliaTasks.runOnEntity(plugin, player, () -> registerPlayer(player));
        }
    }

    public void stop() {
        ScheduledTask current = drainTask;
        drainTask = null;
        if (current != null) {
            try {
                current.cancel();
            } catch (RuntimeException ignored) {
                // Scheduler já encerrado (shutdown).
            }
        }
    }

    public void reset() {
        sortTeams.clear();
        teamEntries.clear();
        onlineIds.clear();
        pending.clear();
        changedTargets.clear();
    }

    public void forget(UUID playerId) {
        if (playerId == null) {
            return;
        }
        onlineIds.remove(playerId);
        sortTeams.remove(playerId);
        teamEntries.remove(playerId);
        NametagHandler.unregisterUser(playerId);
        changedTargets.removeIf(playerId::equals);
        pending.removeIf(pair -> playerId.equals(pair.viewer()) || playerId.equals(pair.target()));
    }

    /**
     * Pré-calcula a chave de ordenação antes/durante o login, sem tocar em {@code Player}.
     * Pode rodar no {@code AsyncPlayerPreLoginEvent} (thread async) ou no join.
     */
    public void prepareJoinIdentity(UUID uuid, String name) {
        if (uuid == null || name == null || !plugin.isEnabled()) {
            return;
        }
        if (!plugin.config().getNametagConfig().isSortingEnabled()) {
            return;
        }
        NickHideManager nickHide = plugin.getNickHideManager();
        String sortName = nickHide == null ? name : nickHide.sortNameFor(uuid, name);
        String team = computeSortTeam(uuid, sortName);
        sortTeams.put(uuid, team);
        TeamEntry existing = teamEntries.get(uuid);
        if (existing == null) {
            teamEntries.put(uuid, new TeamEntry(name, team, EMPTY, EMPTY, false));
        }
    }

    /**
     * Registra o jogador online e o canal Netty. Deve rodar na região dona do jogador.
     */
    public void registerPlayer(Player player) {
        if (player == null || !plugin.isEnabled()) {
            return;
        }
        UUID id = player.getUniqueId();
        onlineIds.add(id);
        NametagHandler.registerUser(player);
        if (plugin.config().getNametagConfig().isSortingEnabled()) {
            prepareTarget(player);
        }
    }

    /**
     * Compatibilidade: agenda o preparo na região dona quando o jogador está online.
     */
    public void precomputeAsync(UUID uuid, String playerName) {
        if (uuid == null) {
            return;
        }
        Player player = Bukkit.getPlayer(uuid);
        if (player == null) {
            FoliaTasks.runAsync(plugin, () -> {
                String next = computeSortTeam(uuid, playerName);
                String previous = sortTeams.put(uuid, next);
                if (previous != null && !previous.equals(next)) {
                    changedTargets.add(uuid);
                }
            });
            return;
        }
        FoliaTasks.runOnEntity(plugin, player, () -> prepareTarget(player));
    }

    /**
     * Prepara nome, time e prefixo/sufixo do target. <b>Deve rodar na região dona.</b>
     * Se algo mudou, os pares são enfileirados imediatamente (o dreno roda em até 2 ticks).
     */
    public void prepareTarget(Player target) {
        if (target == null) {
            return;
        }
        UUID targetId = target.getUniqueId();
        String name = target.getName();
        NametagConfig config = plugin.config().getNametagConfig();
        NickHideManager nickHide = plugin.getNickHideManager();
        // O nome do time não pode carregar o nick real de quem está com /escondernick ativo.
        String sortName = nickHide == null ? name : nickHide.sortNameFor(targetId, name);

        String team = computeSortTeam(targetId, sortName);
        String previousTeam = sortTeams.put(targetId, team);

        Component prefix = EMPTY;
        Component suffix = EMPTY;
        boolean relational = false;
        if (config.isSortingEnabled() && config.isSortingApplyPrefix()) {
            relational = PlaceholderHelper.usesRelationalPlaceholders(config.getSortingPrefix())
                    || PlaceholderHelper.usesRelationalPlaceholders(config.getSortingSuffix());
            if (!relational) {
                prefix = ComponentUtils.format(PlaceholderHelper.applyTarget(target, config.getSortingPrefix()));
                suffix = ComponentUtils.format(PlaceholderHelper.applyTarget(target, config.getSortingSuffix()));
            }
        }

        TeamEntry entry = new TeamEntry(name, team, prefix, suffix, relational);
        TeamEntry previousEntry = teamEntries.put(targetId, entry);

        boolean teamChanged = previousTeam != null && !previousTeam.equals(team);
        boolean entryChanged = previousEntry != null && !previousEntry.equals(entry);
        if (teamChanged || entryChanged) {
            // Dispatch imediato: não espera o próximo ciclo de recompute.
            dispatchTargetImmediate(targetId);
        }
    }

    public void recompute(Player player) {
        if (player == null || !plugin.config().getNametagConfig().isSortingEnabled()) {
            return;
        }
        prepareTarget(player);
        dispatchTargetImmediate(player.getUniqueId());
    }

    public int pendingSize() {
        return pending.size();
    }

    public int fullSyncCount() {
        return 0;
    }

    public int sortCacheSize() {
        return sortTeams.size();
    }

    public String sortTeamFor(UUID playerId) {
        return playerId == null ? null : sortTeams.get(playerId);
    }

    /** Prefixo resolvido em cache para o target (MiniMessage), ou vazio. Thread-safe. */
    public String cachedPrefixFor(UUID targetId) {
        TeamEntry entry = targetId == null ? null : teamEntries.get(targetId);
        if (entry == null || entry.prefix() == null) {
            return "";
        }
        return MiniMessage.miniMessage().serialize(entry.prefix());
    }

    /** Sufixo resolvido em cache para o target (MiniMessage), ou vazio. Thread-safe. */
    public String cachedSuffixFor(UUID targetId) {
        TeamEntry entry = targetId == null ? null : teamEntries.get(targetId);
        if (entry == null || entry.suffix() == null) {
            return "";
        }
        return MiniMessage.miniMessage().serialize(entry.suffix());
    }

    /** Agenda um sync completo para o viewer (roda na região do viewer). */
    public void beginFullSync(Player viewer) {
        if (viewer == null || !plugin.config().getNametagConfig().isSortingEnabled()) {
            return;
        }
        UUID viewerId = viewer.getUniqueId();
        onlineIds.add(viewerId);
        NametagHandler.registerUser(viewer);
        User viewerUser = NametagHandler.user(viewerId);
        List<UUID> targets = new ArrayList<>(onlineIds);
        if (viewerUser == null) {
            for (UUID targetId : targets) {
                pending.add(new Pair(viewerId, targetId));
            }
            return;
        }
        for (UUID targetId : targets) {
            TeamEntry entry = teamEntries.get(targetId);
            if (entry == null) {
                Player target = Bukkit.getPlayer(targetId);
                if (target != null) {
                    FoliaTasks.runOnEntity(plugin, target, () -> prepareTarget(target));
                    pending.add(new Pair(viewerId, targetId, 1));
                }
                continue;
            }
            applyPairToUser(viewerId, viewerUser, targetId, entry);
        }
    }

    /** Roda na região dona do target. */
    public void onPlayerJoinedTab(Player target) {
        if (target == null || !plugin.config().getNametagConfig().isSortingEnabled()) {
            return;
        }
        UUID targetId = target.getUniqueId();
        onlineIds.add(targetId);
        NametagHandler.registerUser(target);
        prepareTarget(target);
        TeamEntry entry = teamEntries.get(targetId);
        if (entry == null) {
            return;
        }
        NametagManager manager = plugin.getNametagManager();
        for (UUID viewerId : new ArrayList<>(onlineIds)) {
            if (manager != null && !manager.isPacketsReady(viewerId)) {
                pending.add(new Pair(viewerId, targetId));
                continue;
            }
            User viewerUser = NametagHandler.user(viewerId);
            if (viewerUser == null) {
                pending.add(new Pair(viewerId, targetId));
                continue;
            }
            applyPairToUser(viewerId, viewerUser, targetId, entry);
        }
    }

    /**
     * Sincronização instantânea no join, nos dois sentidos, sem passar pela fila pendente.
     * Deve rodar na região dona do jogador que entrou.
     */
    public void syncJoinImmediate(Player joining) {
        if (joining == null || !plugin.config().getNametagConfig().isSortingEnabled()) {
            return;
        }
        onPlayerJoinedTab(joining);
        beginFullSync(joining);
    }

    /**
     * Anti-flicker: garante o time do target no viewer antes do pacote ADD_PLAYER.
     * Roda no thread de pacotes, usando apenas mapas concorrentes e o canal do {@link User}.
     */
    public void ensureTeamBeforeAdd(UUID viewerId, UUID targetId, User viewerUser) {
        if (viewerId == null || targetId == null || viewerUser == null || viewerId.equals(targetId)) {
            return;
        }
        if (!plugin.isEnabled() || !plugin.config().getNametagConfig().isSortingEnabled()) {
            return;
        }
        TeamEntry entry = teamEntries.get(targetId);
        if (entry == null) {
            return;
        }
        applyPairToUser(viewerId, viewerUser, targetId, entry);
    }

    /**
     * Recalcula o time de todos os jogadores nas respectivas regiões donas.
     */
    public void recomputeChangedAsync() {
        if (!plugin.config().getNametagConfig().isSortingEnabled()) {
            return;
        }
        for (Player player : Bukkit.getOnlinePlayers()) {
            FoliaTasks.runOnEntity(plugin, player, () -> prepareTarget(player));
        }
    }

    /**
     * Dreno rápido. Agrupa os pares por viewer e agenda <b>uma</b> task por viewer,
     * aplicando o lote inteiro na região dona. Pares inalterados não consomem budget.
     */
    private void drain() {
        if (!plugin.isEnabled()) {
            return;
        }
        NametagConfig config = plugin.config().getNametagConfig();
        if (!config.isSortingEnabled()) {
            return;
        }
        NametagManager manager = plugin.getNametagManager();
        if (manager == null) {
            return;
        }

        UUID changed;
        while ((changed = changedTargets.poll()) != null) {
            dispatchTargetImmediate(changed);
        }
        if (pending.isEmpty()) {
            return;
        }

        // sync-per-tick: 4 -> 4096 pares por dreno (100 ms). Servidor cheio sincroniza em <1s.
        int budget = Math.max(1024, config.getSortingSyncPerTick() * 1024);
        Map<UUID, List<UUID>> batches = new HashMap<>();
        int scheduled = 0;
        Pair pair;
        while (scheduled < budget && (pair = pending.poll()) != null) {
            if (!manager.isPacketsReady(pair.viewer())) {
                continue;
            }
            TeamEntry entry = teamEntries.get(pair.target());
            if (entry == null) {
                // Target ainda não preparado (join concorrente): prepara e re-tenta.
                Player target = Bukkit.getPlayer(pair.target());
                if (target != null && pair.attempts() < 3) {
                    FoliaTasks.runOnEntity(plugin, target, () -> prepareTarget(target));
                    pending.add(new Pair(pair.viewer(), pair.target(), pair.attempts() + 1));
                }
                continue;
            }
            NickHideManager nickHide = plugin.getNickHideManager();
            boolean hasIdentity = nickHide != null && nickHide.hasIdentity(pair.target());
            if (!entry.relational() && !hasIdentity) {
                int cachedHash = cachedHash(entry, isObfuscated(pair.target()));
                if (NametagHandler.matches(pair.viewer(), pair.target(), entry.team(), cachedHash)) {
                    PacketMetrics.recordTeamEnsureSkipped();
                    continue;
                }
            }
            batches.computeIfAbsent(pair.viewer(), id -> new ArrayList<>(8)).add(pair.target());
            scheduled++;
        }

        for (Map.Entry<UUID, List<UUID>> batch : batches.entrySet()) {
            Player viewer = Bukkit.getPlayer(batch.getKey());
            if (viewer == null) {
                continue;
            }
            List<UUID> targets = batch.getValue();
            FoliaTasks.runOnEntity(plugin, viewer, () -> applyBatch(viewer, targets));
        }
    }

    /** Roda na região dona do viewer. */
    private void applyBatch(Player viewer, List<UUID> targets) {
        if (viewer == null || targets == null) {
            return;
        }
        for (UUID targetId : targets) {
            if (!plugin.isEnabled()) {
                return;
            }
            TeamEntry entry = teamEntries.get(targetId);
            if (entry != null) {
                applyPair(viewer, targetId, entry);
            }
        }
    }

    /** Roda na região dona do viewer. */
    private boolean applyPair(Player viewer, UUID targetId, TeamEntry entry) {
        NametagConfig config = plugin.config().getNametagConfig();
        Component prefix = entry.prefix();
        Component suffix = entry.suffix();
        boolean obfuscated = isObfuscated(targetId);

        if (config.isSortingApplyPrefix() && !obfuscated && entry.relational()) {
            // Fronteira documentada: PAPI relacional depende dos dois Players.
            Player target = Bukkit.getPlayer(targetId);
            if (target == null) {
                return false;
            }
            prefix = ComponentUtils.format(PlaceholderHelper.apply(viewer, target, config.getSortingPrefix()));
            suffix = ComponentUtils.format(PlaceholderHelper.apply(viewer, target, config.getSortingSuffix()));
        } else if (obfuscated) {
            prefix = EMPTY;
            suffix = EMPTY;
        }

        NickHideManager nickHide = plugin.getNickHideManager();
        String displayedName = nickHide == null
                ? entry.name()
                : nickHide.displayNameForViewer(viewer, targetId, entry.name());

        int hash = Objects.hash(entry.team(), displayedName, prefix, suffix);
        if (NametagHandler.matches(viewer.getUniqueId(), targetId, entry.team(), hash)) {
            PacketMetrics.recordTeamEnsureSkipped();
            return false;
        }
        return NametagHandler.ensure(targetId, displayedName, viewer, entry.team(), prefix, suffix, hash);
    }

    /**
     * Aplica o time de um target a um viewer usando apenas o canal Netty do {@link User}
     * e dados cacheados. Pode rodar em qualquer thread (inclusive na thread de pacotes).
     */
    private void applyPairToUser(UUID viewerId, User viewerUser, UUID targetId, TeamEntry entry) {
        if (viewerId == null || viewerUser == null || targetId == null || entry == null) {
            return;
        }
        NametagConfig config = plugin.config().getNametagConfig();
        Component prefix = entry.prefix();
        Component suffix = entry.suffix();
        boolean obfuscated = isObfuscated(targetId);
        if (obfuscated) {
            prefix = EMPTY;
            suffix = EMPTY;
        } else if (config.isSortingApplyPrefix() && entry.relational()) {
            // Relacionais dependem dos dois Players: o dreno na região do viewer atualiza depois.
            prefix = EMPTY;
            suffix = EMPTY;
        }
        NickHideManager nickHide = plugin.getNickHideManager();
        String displayedName = nickHide == null
                ? entry.name()
                : nickHide.displayNameForViewer(viewerId, targetId, entry.name());
        int hash = Objects.hash(entry.team(), displayedName, prefix, suffix);
        if (NametagHandler.matches(viewerId, targetId, entry.team(), hash)) {
            PacketMetrics.recordTeamEnsureSkipped();
            return;
        }
        NametagHandler.ensureForUser(targetId, displayedName, viewerId, viewerUser,
                entry.team(), prefix, suffix, hash);
    }

    /**
     * Envia imediatamente o time de um target a todos os viewers online usando seus canais
     * (fallback para a fila quando o viewer ainda não tem canal/está pronto).
     */
    private void dispatchTargetImmediate(UUID targetId) {
        if (targetId == null) {
            return;
        }
        TeamEntry entry = teamEntries.get(targetId);
        if (entry == null) {
            return;
        }
        NametagManager manager = plugin.getNametagManager();
        if (onlineIds.isEmpty()) {
            enqueuePairsForTarget(targetId);
            return;
        }
        for (UUID viewerId : new ArrayList<>(onlineIds)) {
            if (manager != null && !manager.isPacketsReady(viewerId)) {
                pending.add(new Pair(viewerId, targetId));
                continue;
            }
            User viewerUser = NametagHandler.user(viewerId);
            if (viewerUser == null) {
                pending.add(new Pair(viewerId, targetId));
                continue;
            }
            applyPairToUser(viewerId, viewerUser, targetId, entry);
        }
    }

    private void enqueuePairsForTarget(UUID targetId) {
        NametagManager manager = plugin.getNametagManager();
        if (manager == null || targetId == null) {
            return;
        }
        for (Player viewer : Bukkit.getOnlinePlayers()) {
            UUID viewerId = viewer.getUniqueId();
            if (!manager.isViewerReady(viewerId) || !manager.isPacketsReady(viewerId)) {
                continue;
            }
            pending.add(new Pair(viewerId, targetId));
        }
    }

    private boolean isObfuscated(UUID targetId) {
        NickHideManager nickHide = plugin.getNickHideManager();
        return nickHide != null && nickHide.getMode(targetId) == NickHideMode.OBFUSCATED;
    }

    private static int cachedHash(TeamEntry entry, boolean obfuscated) {
        if (obfuscated) {
            return Objects.hash(entry.team(), entry.name(), EMPTY, EMPTY);
        }
        return Objects.hash(entry.team(), entry.name(), entry.prefix(), entry.suffix());
    }

    private String computeSortTeam(UUID uuid, String playerName) {
        NametagConfig config = plugin.config().getNametagConfig();
        if (!config.isSortingEnabled()) {
            return uniqueSuffix(uuid, TEAM_MAX);
        }
        NickHideManager nickHide = plugin.getNickHideManager();
        String sortName = nickHide == null ? playerName : nickHide.sortNameFor(uuid, playerName);
        // Com /escondernick ativo, ordena como o grupo default (peso 0) pelo fakeName.
        boolean asDefault = nickHide != null
                && nickHide.hasIdentity(uuid)
                && plugin.config().getNickHideConfig().isTabSortAsDefault();

        StringBuilder team = new StringBuilder(TEAM_MAX);
        for (String type : config.getSortingTypes()) {
            appendRule(uuid, sortName, type, team, asDefault);
        }
        while (team.length() < ORDER_WIDTH) {
            team.append('-');
        }
        team.append(uniqueSuffix(uuid, UNIQUE_SUFFIX));
        return team.toString();
    }

    /** Base36 de largura fixa: '0'..'9' < 'a'..'z' em ASCII, logo a ordem lexicográfica = numérica. */
    private static String padBase36(long value, int width) {
        String encoded = Long.toString(Math.max(0L, value), 36);
        if (encoded.length() >= width) {
            return encoded.substring(encoded.length() - width);
        }
        StringBuilder builder = new StringBuilder(width);
        for (int i = encoded.length(); i < width; i++) {
            builder.append('0');
        }
        builder.append(encoded);
        return builder.toString();
    }

    private static String uniqueSuffix(UUID uuid, int length) {
        long hash = uuid.getMostSignificantBits() ^ (uuid.getLeastSignificantBits() * 0x9E3779B97F4A7C15L);
        hash ^= (hash >>> 33);
        hash *= 0xff51afd7ed558ccdL;
        hash ^= (hash >>> 33);
        return padBase36(hash & Long.MAX_VALUE, length);
    }

    private void appendRule(UUID uuid, String playerName, String raw, StringBuilder team, boolean asDefault) {
        if (raw == null || raw.isBlank() || team.length() >= ORDER_WIDTH) {
            return;
        }
        int colon = raw.indexOf(':');
        String kind = (colon < 0 ? raw : raw.substring(0, colon)).trim().toUpperCase(Locale.ROOT);
        String arg = colon < 0 ? "" : raw.substring(colon + 1).trim();
        switch (kind) {
            case "GROUPS" -> {
                if (team.length() < 2) {
                    team.append(encodeGroups(uuid, arg, asDefault));
                }
            }
            case "PLACEHOLDER_HIGH_TO_LOW" -> appendWeight(uuid, team, true, asDefault);
            case "PLACEHOLDER_LOW_TO_HIGH" -> appendWeight(uuid, team, false, asDefault);
            case "PLACEHOLDER_A_TO_Z" -> appendName(playerName, team, true);
            case "PLACEHOLDER_Z_TO_A" -> appendName(playerName, team, false);
            default -> {
            }
        }
    }

    private void appendWeight(UUID uuid, StringBuilder team, boolean highFirst, boolean asDefault) {
        if (team.length() >= WEIGHT_WIDTH) {
            return;
        }
        String encoded = encodeNumber(uuid, highFirst, asDefault);
        int space = WEIGHT_WIDTH - team.length();
        team.append(encoded, 0, Math.min(space, encoded.length()));
    }

    private void appendName(String playerName, StringBuilder team, boolean aToZ) {
        int room = ORDER_WIDTH - team.length();
        if (room <= 0) {
            return;
        }
        // Usa todo o espaço restante: com peso = 7 chars; sem peso = 11 chars.
        team.append(fixedText(playerName, room, aToZ));
    }

    private String encodeGroups(UUID uuid, String arg, boolean asDefault) {
        String primary = (asDefault ? "default" : LuckPermsHook.primaryGroup(uuid)).toLowerCase(Locale.ROOT);
        String[] groups = arg.split(",");
        int index = groups.length;
        if (!primary.isEmpty()) {
            for (int i = 0; i < groups.length; i++) {
                if (groups[i].trim().equalsIgnoreCase(primary)) {
                    index = i;
                    break;
                }
            }
        }
        return String.format("%02d", Math.min(index, 99));
    }

    private String encodeNumber(UUID uuid, boolean highFirst, boolean asDefault) {
        long value = asDefault ? 0L : LuckPermsHook.effectiveSortWeight(uuid);
        long shifted = Math.clamp(value + 50_000L, 0L, 100_000L);
        if (highFirst) {
            shifted = 100_000L - shifted;
        }
        return padBase36(shifted, WEIGHT_WIDTH);
    }

    /**
     * Nome normalizado para ordenação: lower-case (Locale.ROOT), sem o prefixo {@code *}
     * do Floodgate/Bedrock, mantendo apenas {@code [a-z0-9]}. Separadores como {@code _}
     * são ignorados de forma determinística; nomes que normalizam igual são desempatados
     * pelo sufixo único.
     */
    private static String fixedText(String raw, int width, boolean aToZ) {
        StringBuilder builder = new StringBuilder(width);
        String lower = stripBedrockPrefix(raw).toLowerCase(Locale.ROOT);
        for (int i = 0; i < lower.length() && builder.length() < width; i++) {
            char c = lower.charAt(i);
            if (c >= 'a' && c <= 'z') {
                builder.append(aToZ ? c : (char) ('z' - (c - 'a')));
            } else if (c >= '0' && c <= '9') {
                builder.append(aToZ ? c : (char) ('9' - (c - '0')));
            }
        }
        while (builder.length() < width) {
            builder.append('-');
        }
        return builder.toString();
    }

    private static String stripBedrockPrefix(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        int start = 0;
        while (start < raw.length() && raw.charAt(start) == '*') {
            start++;
        }
        return raw.substring(start);
    }

    private record Pair(UUID viewer, UUID target, int attempts) {
        Pair(UUID viewer, UUID target) {
            this(viewer, target, 0);
        }
    }

    private record TeamEntry(String name, String team, Component prefix, Component suffix, boolean relational) {}
}
