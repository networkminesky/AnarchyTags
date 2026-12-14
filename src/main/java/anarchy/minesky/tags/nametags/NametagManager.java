package anarchy.minesky.tags.nametags;

import anarchy.minesky.tags.AnarchyTags;
import anarchy.minesky.tags.api.AnarchyTagsAPI;
import anarchy.minesky.tags.api.NametagVisibilityFilter;
import anarchy.minesky.tags.config.NametagConfig;
import anarchy.minesky.tags.nick.NickHideMode;
import anarchy.minesky.tags.region.RegionSnapshot;
import anarchy.minesky.tags.region.RegionSnapshotStore;
import anarchy.minesky.tags.sorting.TabOrder;
import anarchy.minesky.tags.util.FoliaTasks;
import anarchy.minesky.tags.utils.handlers.NametagHandler;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Registro de nametags por jogador.
 *
 * <p>Os mapas são concorrentes. Toda mutação de {@link Nametag} (display, texto, mount)
 * é despachada para a região dona via {@code player.getScheduler()}.</p>
 */
public class NametagManager implements AnarchyTagsAPI {

    private final AnarchyTags plugin;
    private final TabOrder tabOrder;
    private final RegionSnapshotStore snapshots;
    private final Map<UUID, Nametag> nametags = new ConcurrentHashMap<>();
    private final Map<UUID, String> customFormats = new ConcurrentHashMap<>();
    private final Set<UUID> viewerReady = ConcurrentHashMap.newKeySet();
    private final Map<UUID, Long> packetsAfterMs = new ConcurrentHashMap<>();
    private final List<NametagVisibilityFilter> visibilityFilters = new CopyOnWriteArrayList<>();
    private volatile List<NametagVisibilityFilter> sortedFilters = List.of();
    private final Map<Integer, UUID> ownerByEntityId = new ConcurrentHashMap<>();
    /** target -> viewer -> rastreado? (true = tracking ativo, false = untrack explícito). */
    private final Map<UUID, Map<UUID, Boolean>> trackedPairs = new ConcurrentHashMap<>();
    /**
     * Jogadores que já estavam online no load/reload do plugin (bootstrap).
     * Apenas pares entre dois jogadores deste conjunto podem ficar UNKNOWN (permissivo);
     * jogadores que entram por join normal começam como UNTRACKED.
     */
    private final Set<UUID> bootstrapPlayers = ConcurrentHashMap.newKeySet();

    public NametagManager(TabOrder tabOrder) {
        this.tabOrder = tabOrder;
        this.plugin = AnarchyTags.getInstance();
        this.snapshots = new RegionSnapshotStore(plugin);
    }

    public RegionSnapshotStore snapshots() {
        return snapshots;
    }

    /** Deve rodar na região dona do jogador. */
    public RegionSnapshot captureSnapshot(Player player) {
        return snapshots.capture(player);
    }

    /** Deve rodar na região dona do jogador; usa o novo estado de sneak explicitamente. */
    public RegionSnapshot captureSnapshot(Player player, boolean sneaking) {
        return snapshots.capture(player, sneaking);
    }

    /**
     * Marca os jogadores já online no {@code bootstrapOnlinePlayers()} (load/reload).
     * Só os pares entre eles herdam o estado UNKNOWN.
     */
    public void markBootstrap(Player player) {
        if (player != null) {
            bootstrapPlayers.add(player.getUniqueId());
        }
    }

    /**
     * Registra o resultado de {@code PlayerTrackEntityEvent}/{@code PlayerUntrackEntityEvent}.
     * Enquanto o estado for {@code false} o plugin nunca spawna o display para esse par.
     */
    public void setTracked(UUID viewerId, UUID targetId, boolean tracked) {
        if (viewerId == null || targetId == null) {
            return;
        }
        trackedPairs.computeIfAbsent(targetId, id -> new ConcurrentHashMap<>()).put(viewerId, tracked);
    }

    /**
     * Estado de tracking do par:
     * <ul>
     *     <li>{@code true} = tracking confirmado pelo evento;</li>
     *     <li>{@code false} = untrack explícito ou par novo de join normal (bloqueado);</li>
     *     <li>{@code null} = desconhecido — somente quando <b>os dois</b> jogadores já
     *     estavam online no load/reload do plugin (não há evento novo para eles).</li>
     * </ul>
     */
    public Boolean trackingState(UUID viewerId, UUID targetId) {
        if (viewerId == null || targetId == null) {
            return null;
        }
        Map<UUID, Boolean> viewers = trackedPairs.get(targetId);
        Boolean explicit = viewers == null ? null : viewers.get(viewerId);
        if (explicit != null) {
            return explicit;
        }
        if (bootstrapPlayers.contains(viewerId) && bootstrapPlayers.contains(targetId)) {
            return null;
        }
        return Boolean.FALSE;
    }

    private void forgetTracking(UUID playerId) {
        if (playerId == null) {
            return;
        }
        bootstrapPlayers.remove(playerId);
        trackedPairs.remove(playerId);
        for (Map<UUID, Boolean> viewers : trackedPairs.values()) {
            viewers.remove(playerId);
        }
        trackedPairs.values().removeIf(Map::isEmpty);
    }

    /** Atualiza o índice entityId -> UUID após respawn (o ServerPlayer é recriado). */
    void reindexEntity(Player player) {
        if (player != null) {
            ownerByEntityId.put(player.getEntityId(), player.getUniqueId());
        }
    }

    /**
     * Reset de respawn — deve rodar na região dona. Destrói e re-spawna os displays
     * com o novo entity id, evitando tags paradas no local da morte/spawn.
     */
    public void onPlayerRespawn(Player player) {
        if (player == null) {
            return;
        }
        snapshots.capture(player);
        reindexEntity(player);
        Nametag tag = nametags.get(player.getUniqueId());
        if (tag == null) {
            return;
        }
        tag.resetViewers();
        tag.updateVisibility(Integer.MAX_VALUE / 4);
    }

    public Nametag get(Player player) {
        return player == null ? null : nametags.get(player.getUniqueId());
    }

    public Nametag get(UUID playerId) {
        return playerId == null ? null : nametags.get(playerId);
    }

    public Collection<Nametag> getAll() {
        return nametags.values();
    }

    List<String> getLinesFor(UUID playerId) {
        String custom = customFormats.get(playerId);
        if (custom != null) {
            return List.of(custom);
        }
        return plugin.config().getNametagConfig().getLines();
    }

    List<String> getLinesFor(Player player) {
        return player == null ? plugin.config().getNametagConfig().getLines() : getLinesFor(player.getUniqueId());
    }

    public boolean isViewerReady(Player viewer) {
        return viewer != null && isViewerReady(viewer.getUniqueId());
    }

    public boolean isViewerReady(UUID viewerId) {
        return viewerId != null && viewerReady.contains(viewerId);
    }

    public boolean isPacketsReady(Player viewer) {
        return viewer != null && isPacketsReady(viewer.getUniqueId());
    }

    public boolean isPacketsReady(UUID viewerId) {
        if (viewerId == null) {
            return false;
        }
        Long after = packetsAfterMs.get(viewerId);
        return after != null && System.currentTimeMillis() >= after;
    }

    public void clearViewerReady(Player player) {
        if (player != null) {
            UUID id = player.getUniqueId();
            viewerReady.remove(id);
            packetsAfterMs.remove(id);
        }
    }

    public TabOrder tabOrder() {
        return tabOrder;
    }

    public long millisUntilPacketsReady(Player viewer) {
        if (viewer == null) {
            return 0;
        }
        Long after = packetsAfterMs.get(viewer.getUniqueId());
        if (after == null) {
            return 0;
        }
        long diff = after - System.currentTimeMillis();
        return Math.max(0, diff);
    }

    /** Init na thread da entidade — sem delay artificial. */
    public void scheduleJoin(Player player) {
        if (player == null) {
            return;
        }
        NametagConfig config = plugin.config().getNametagConfig();
        long initTicks = Math.max(0, config.getJoinInitDelayTicks());
        if (initTicks <= 0) {
            FoliaTasks.runOnEntity(plugin, player, () -> startJoin(player));
        } else {
            FoliaTasks.runOnEntityDelayed(plugin, player, () -> startJoin(player), initTicks);
        }
    }

    public void create(Player player) {
        scheduleJoin(player);
    }

    private void startJoin(Player player) {
        UUID id = player.getUniqueId();
        if (!player.isOnline()) {
            return;
        }

        snapshots.capture(player);

        Nametag existing = nametags.remove(id);
        if (existing != null) {
            existing.dispose();
            existing.hideForAll();
        }

        nametags.put(id, new Nametag(this, player));
        ownerByEntityId.put(player.getEntityId(), id);
        tabOrder.prepareTarget(player);
        AnarchyTags.getInstance().getNickHideManager().restoreOnJoin(player);

        packetsAfterMs.put(id, System.currentTimeMillis());
        viewerReady.add(id);
        activate(player);
    }

    private void activate(Player player) {
        UUID id = player.getUniqueId();
        if (!player.isOnline() || !nametags.containsKey(id)) {
            return;
        }

        packetsAfterMs.put(id, System.currentTimeMillis());

        Nametag own = nametags.get(id);
        if (own != null) {
            own.updateVisibility(Integer.MAX_VALUE / 4);
        }
        presentAllTagsToViewer(player);

        refreshVisibilityAfterPackets(player);

        // Instantâneo: sem espera artificial de 15 ticks. O dreno rápido do TabOrder
        // (2 ticks) agrupa os pacotes por viewer.
        tabOrder.onPlayerJoinedTab(player);
        tabOrder.beginFullSync(player);
    }

    /** Spawna todas as tags 3D visíveis para quem acabou de entrar. */
    public void presentAllTagsToViewer(Player viewer) {
        if (viewer == null || !isViewerReady(viewer)) {
            return;
        }
        RegionSnapshot viewerSnapshot = snapshots.get(viewer);
        if (viewerSnapshot == null) {
            return;
        }
        for (Nametag tag : nametags.values()) {
            if (tag.getPlayerId().equals(viewer.getUniqueId())) {
                continue;
            }
            FoliaTasks.runOnEntity(plugin, tag.getPlayer(), () -> tag.presentTo(viewerSnapshot));
        }
    }

    /**
     * Id do TextDisplay para injetar no SetPassengers do veículo, ou -1.
     */
    public int displayPassengerId(int vehicleEntityId, Player viewer) {
        UUID ownerId = ownerByEntityId.get(vehicleEntityId);
        if (ownerId == null || viewer == null) {
            return -1;
        }
        Nametag tag = nametags.get(ownerId);
        if (tag == null || !tag.isSpawnedForViewer(viewer)) {
            return -1;
        }
        if (Boolean.FALSE.equals(trackingState(viewer.getUniqueId(), ownerId))) {
            return -1;
        }
        return tag.getDisplayEntityId();
    }

    /** Reposiciona após o teleporte com delay seguro para o Folia carregar as chunks. */
    public void afterPlayerTeleported(Player player) {
        if (player == null) {
            return;
        }
        if (!plugin.config().getNametagConfig().isEnabled()) {
            return;
        }
        UUID id = player.getUniqueId();
        // Evento roda na região dona.
        snapshots.capture(player);
        ownerByEntityId.put(player.getEntityId(), id);

        // Espera 3 ticks para a chunk carregar no cliente.
        FoliaTasks.runOnEntityDelayed(plugin, player, () -> {
            Nametag own = nametags.get(id);
            if (own != null) {
                own.tick();
                own.updateVisibility(Integer.MAX_VALUE / 4);
            }
            for (Nametag tag : nametags.values()) {
                if (tag == own) {
                    continue;
                }
                FoliaTasks.runOnEntity(plugin, tag.getPlayer(), () -> tag.refreshViewer(id));
            }
        }, 3L);
    }

    /** Garante que todos veem a tag de um jogador (ex.: após init). */
    public void presentPlayerToAllViewers(Player target) {
        Nametag tag = get(target);
        if (tag == null) {
            return;
        }
        FoliaTasks.runOnEntity(plugin, target, () -> tag.updateVisibility(Integer.MAX_VALUE / 4));
    }

    /** Reaplica esconder nick após join (sem invalidar cache visual). */
    public void refreshVisibilityAfterPackets(Player player) {
        if (player == null) {
            return;
        }
        NickHideMode mode = plugin.getNickHideManager().getMode(player);
        if (mode == NickHideMode.OFF) {
            return;
        }
        RegionSnapshot viewerSnapshot = snapshots.get(player);
        if (viewerSnapshot == null) {
            return;
        }
        Nametag own = nametags.get(player.getUniqueId());
        if (own != null) {
            if (mode == NickHideMode.FULL_HIDDEN) {
                own.hideForAll();
            }
            own.updateVisibility(32);
        }
        for (Nametag tag : nametags.values()) {
            if (tag.getPlayerId().equals(player.getUniqueId())) {
                continue;
            }
            FoliaTasks.runOnEntity(plugin, tag.getPlayer(), () -> tag.presentTo(viewerSnapshot));
        }
    }

    public void discardNametag(Player player) {
        if (player == null) {
            return;
        }
        UUID id = player.getUniqueId();
        Nametag removed = nametags.remove(id);
        if (removed != null) {
            FoliaTasks.runOnEntity(plugin, player, removed::hideForAll);
        }
    }

    public void remove(Player player) {
        if (player == null) {
            return;
        }
        UUID id = player.getUniqueId();
        snapshots.remove(id);
        forgetTracking(id);
        NametagHandler.clearTarget(player);
        tabOrder.forget(id);
        ownerByEntityId.entrySet().removeIf(entry -> id.equals(entry.getValue()));
        Nametag nametag = nametags.remove(id);
        if (nametag != null) {
            nametag.dispose();
            nametag.hideForAll();
        }
        for (Nametag existing : nametags.values()) {
            existing.forgetViewer(id);
        }
    }

    /**
     * Atualiza as preferências visuais do viewer. Captura o snapshot na região dele e
     * delega o refresh do texto para a região dona de cada tag.
     */
    public void refreshViewFor(Player viewer) {
        if (viewer == null) {
            return;
        }
        UUID viewerId = viewer.getUniqueId();
        FoliaTasks.runOnEntity(plugin, viewer, () -> {
            RegionSnapshot viewerSnapshot = snapshots.capture(viewer);
            if (viewerSnapshot == null) {
                return;
            }
            for (Nametag nametag : nametags.values()) {
                if (!nametag.getViewers().contains(viewerId)) {
                    continue;
                }
                FoliaTasks.runOnEntity(plugin, nametag.getPlayer(), () -> nametag.refreshViewer(viewerId));
            }
        });
    }

    public void createAll() {
        for (Player player : Bukkit.getOnlinePlayers()) {
            scheduleJoin(player);
        }
    }

    /** Recarrega config nas tags já spawnadas — sem destroy/spawn (evita protocol error). */
    public void reloadOnline() {
        for (Player player : Bukkit.getOnlinePlayers()) {
            UUID id = player.getUniqueId();
            if (!nametags.containsKey(id)) {
                scheduleJoin(player);
                continue;
            }
            FoliaTasks.runOnEntity(plugin, player, () -> {
                snapshots.capture(player);
                Nametag tag = nametags.get(id);
                if (tag == null) {
                    return;
                }
                tag.invalidateVisuals();
                tag.updateVisibility(Integer.MAX_VALUE / 4);
                tag.forceRefreshAllViewerTexts();
                tag.updateSeeThrough();
                tabOrder.recompute(player);
                tabOrder.beginFullSync(player);
            });
        }
    }

    public void removeAll() {
        List<Nametag> tags = new ArrayList<>(nametags.values());
        nametags.clear();
        viewerReady.clear();
        packetsAfterMs.clear();
        ownerByEntityId.clear();
        snapshots.clear();
        trackedPairs.clear();
        bootstrapPlayers.clear();
        for (Nametag tag : tags) {
            tag.dispose();
            tag.hideForAllShutdown();
            NametagHandler.clearTarget(tag.getPlayer());
        }
        tabOrder.reset();
        NametagHandler.reset();
    }

    public boolean passesExternalVisibility(Player viewer, Player target) {
        if (viewer == null || target == null) {
            return false;
        }
        return passesExternalVisibility(viewer.getUniqueId(), target);
    }

    public boolean passesExternalVisibility(UUID viewerId, Player target) {
        List<NametagVisibilityFilter> filters = sortedFilters;
        if (filters.isEmpty()) {
            return true;
        }
        if (viewerId == null || target == null) {
            return false;
        }
        Player viewer = Bukkit.getPlayer(viewerId);
        if (viewer == null) {
            return false;
        }
        return VisibilityFilterChain.passes(filters, viewer, target);
    }

    @Override
    public void registerVisibilityFilter(@NotNull NametagVisibilityFilter filter) {
        visibilityFilters.add(filter);
        refreshSortedFilters();
    }

    @Override
    public void unregisterVisibilityFilter(@NotNull NametagVisibilityFilter filter) {
        visibilityFilters.remove(filter);
        refreshSortedFilters();
    }

    private void refreshSortedFilters() {
        sortedFilters = visibilityFilters.stream()
                .sorted(Comparator.comparingInt(NametagVisibilityFilter::priority).reversed())
                .toList();
    }

    @Override
    public boolean isNametagVisibleFor(@NotNull Player viewer, @NotNull Player target) {
        Nametag tag = get(target);
        if (tag == null) {
            return false;
        }
        return tag.canShowTo(snapshots.get(viewer));
    }

    @Override
    public @NotNull NickHideMode getNickHideMode(@NotNull Player player) {
        return plugin.getNickHideManager().getMode(player);
    }

    @Override
    public boolean isNickLineEnabled(@NotNull Player player) {
        return plugin.getNickHideManager().isNickLineEnabled(player);
    }

    @Override
    public void refreshVisibilityFor(@NotNull Player target) {
        Nametag nametag = get(target);
        if (nametag == null) {
            return;
        }
        FoliaTasks.runOnEntity(plugin, target, () -> {
            nametag.updateVisibility(Integer.MAX_VALUE / 4);
            nametag.forceRefreshAllViewerTexts();
        });
    }

    @Override
    public void refreshTag(@NotNull Player target) {
        Nametag nametag = get(target);
        if (nametag == null) {
            return;
        }
        FoliaTasks.runOnEntity(plugin, target, () -> {
            if (isViewerReady(target)) {
                nametag.updateVisibility(16);
                nametag.refreshAllViewerTextsIfChanged();
            }
        });
    }

    @Override
    public void setCustomFormat(@NotNull Player player, @Nullable String format) {
        if (format == null || format.isBlank()) {
            customFormats.remove(player.getUniqueId());
        } else {
            customFormats.put(player.getUniqueId(), format);
        }
        refreshTag(player);
    }

    @Override
    public void reload() {
        AnarchyTags.getInstance().reloadPlugin();
    }
}
