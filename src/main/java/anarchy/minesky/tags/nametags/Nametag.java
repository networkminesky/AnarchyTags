package anarchy.minesky.tags.nametags;

import anarchy.minesky.tags.AnarchyTags;
import anarchy.minesky.tags.config.NametagConfig;
import anarchy.minesky.tags.entities.ClientTextDisplay;
import anarchy.minesky.tags.entities.TextDisplayDefaults;
import anarchy.minesky.tags.hook.VoiceChatBridge;
import anarchy.minesky.tags.nick.NickHideManager;
import anarchy.minesky.tags.nick.NickHideMode;
import anarchy.minesky.tags.region.RegionSnapshot;
import anarchy.minesky.tags.voice.VoiceIconService;
import anarchy.minesky.tags.utils.ComponentUtils;
import anarchy.minesky.tags.utils.helpers.PlaceholderHelper;
import com.github.retrooper.packetevents.util.Vector3f;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Color;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.util.Vector;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Nametag virtual de um jogador.
 *
 * <p><b>Invariante Folia:</b> métodos que mutam o {@link ClientTextDisplay} (texto, fundo,
 * flags, passenger/mount) só podem ser chamados na região dona de {@link #player}. Por isso
 * toda a decisão de visibilidade usa {@link RegionSnapshot} — nunca lemos estado de outro
 * {@code Player}.</p>
 */
public class Nametag {

    private final AnarchyTags plugin;
    private final NametagManager manager;
    private final Player player;
    private final UUID playerId;
    private final ClientTextDisplay display;
    private final Set<UUID> viewers = ConcurrentHashMap.newKeySet();
    private final Map<UUID, Visual> lastVisual = new ConcurrentHashMap<>();
    private final Map<UUID, Integer> mountHash = new ConcurrentHashMap<>();
    /** Location reutilizada no tick para evitar alocações. Uso exclusivo da região dona. */
    private final Location tickLocation;
    private int textCursor;
    private int sweepCursor;

    private final boolean hideSelf;
    private final int visibilityDistance;
    private final boolean hideInSpectator;
    private final boolean hideInVanish;
    private volatile boolean sneaking;
    /** Marca a tag como removida do manager; impede tasks antigas de (re)spawnar displays. */
    private volatile boolean disposed;
    /** Detecta respawn/troca de entidade (o entity id do ServerPlayer muda). */
    private int lastEntityId;

    public Nametag(NametagManager manager, Player player) {
        this.plugin = AnarchyTags.getInstance();
        this.manager = manager;
        this.player = player;
        this.playerId = player.getUniqueId();
        this.lastEntityId = player.getEntityId();

        NametagConfig config = plugin.config().getNametagConfig();
        this.hideSelf = config.shouldHideSelf();
        this.visibilityDistance = config.getVisibilityDistance();
        this.hideInSpectator = config.isHideInSpectator();
        this.hideInVanish = config.isHideInVanish();

        // getLocation() já devolve cópia; inicia na altura dos olhos para evitar spawn no pé.
        Location spawnLoc = player.getLocation().add(0, 1.8, 0);
        this.display = new ClientTextDisplay(spawnLoc);
        this.display.setDefaultTranslation(new Vector3f(
                (float) config.getTranslation().getX(),
                (float) config.getTranslation().getY(),
                (float) config.getTranslation().getZ()
        ));
        this.display.setScale(config.getScale());
        this.display.setTextAlignment(config.getTextAlignment());
        this.sneaking = player.isSneaking();
        this.display.setSeeThrough(!this.sneaking && config.isSeeThrough());
        this.display.setBillboard(config.getBillboard());
        this.tickLocation = new Location(spawnLoc.getWorld(), spawnLoc.getX(), spawnLoc.getY(), spawnLoc.getZ());
    }

    public Player getPlayer() {
        return player;
    }

    public UUID getPlayerId() {
        return playerId;
    }

    public boolean isDisposed() {
        return disposed;
    }

    /**
     * Marca a tag como descartada. Deve ser chamado na região dona antes de removê-la
     * do manager; qualquer task enfileirada depois disso vira no-op.
     */
    public void dispose() {
        disposed = true;
    }

    public int getVisibilityDistance() {
        return visibilityDistance;
    }

    public Set<UUID> getViewers() {
        return viewers;
    }

    public int getViewerCount() {
        return viewers.size();
    }

    public int getSpawnedViewerCount() {
        return display.getSpawnedViewerCount();
    }

    public int getDisplayEntityId() {
        return display.getEntityId();
    }

    public boolean isSpawnedForViewer(Player viewer) {
        return viewer != null && display.isSpawnedFor(viewer.getUniqueId());
    }

    public void hideForAll() {
        for (UUID viewerId : List.copyOf(viewers)) {
            hide(viewerId);
        }
    }

    /**
     * Variante de shutdown: limpa o estado e envia só DestroyEntities, sem ler
     * {@code player.getPassengers()} na thread de desligamento.
     */
    public void hideForAllShutdown() {
        for (UUID viewerId : List.copyOf(viewers)) {
            viewers.remove(viewerId);
            lastVisual.remove(viewerId);
            mountHash.remove(viewerId);
            Player viewer = Bukkit.getPlayer(viewerId);
            if (viewer != null) {
                display.destroy(viewer);
            } else {
                display.forget(viewerId);
            }
        }
    }

    public void invalidateVisuals() {
        lastVisual.clear();
    }

    public void invalidateVisual(UUID viewerId) {
        if (viewerId != null) {
            lastVisual.remove(viewerId);
        }
    }

    public void updateVisibilityForAll() {
        updateVisibility(48);
    }

    /**
     * Recalcula a visibilidade deste jogador para os snapshots conhecidos.
     * Deve rodar na região dona.
     */
    public int updateVisibility(int showBudget) {
        if (disposed || !player.isOnline()) {
            return 0;
        }
        RegionSnapshot self = manager.captureSnapshot(player);
        if (self == null) {
            return 0;
        }
        this.sneaking = self.sneaking();
        placeAboveHead();

        if (!self.online() || self.dead()) {
            hideForAll();
            return 0;
        }

        for (UUID viewerId : List.copyOf(viewers)) {
            RegionSnapshot viewer = manager.snapshots().get(viewerId);
            if (viewer == null || !canShowTo(viewer, self)) {
                hide(viewerId);
            }
        }

        int shown = 0;
        int budget = showBudget <= 0 ? Integer.MAX_VALUE : showBudget;
        for (RegionSnapshot candidate : manager.snapshots().all()) {
            if (shown >= budget) {
                break;
            }
            if (candidate.playerId().equals(playerId) || viewers.contains(candidate.playerId())) {
                continue;
            }
            if (!canShowTo(candidate, self)) {
                continue;
            }
            if (show(candidate)) {
                shown++;
            }
        }
        return shown;
    }

    /** Compatibilidade com a API antiga — ignora {@code maxDistSq} e usa o snapshot. */
    public boolean canShowTo(Player viewer, double maxDistSq) {
        return canShowTo(manager.snapshots().get(viewer));
    }

    /** Thread-safe: usa apenas snapshots e mapas concorrentes. */
    public boolean canShowTo(RegionSnapshot viewer) {
        return !disposed && canShowTo(viewer, manager.snapshots().get(playerId));
    }

    private boolean canShowTo(RegionSnapshot viewer, RegionSnapshot self) {
        if (disposed || viewer == null || self == null) {
            return false;
        }
        if (!viewer.online() || viewer.dead()) {
            return false;
        }
        if (!self.online() || self.dead()) {
            return false;
        }
        if (hideSelf && playerId.equals(viewer.playerId())) {
            return false;
        }
        // Explicitamente destrackeado pelo cliente: nunca spawnar (evita display órfão).
        Boolean tracked = manager.trackingState(viewer.playerId(), playerId);
        if (tracked != null && !tracked) {
            return false;
        }
        if (!manager.isViewerReady(viewer.playerId()) || !manager.isPacketsReady(viewer.playerId())) {
            return false;
        }
        if (hideInSpectator && self.gameMode() == GameMode.SPECTATOR) {
            return false;
        }
        if (hideInVanish && self.vanished()) {
            return false;
        }
        if (self.invisible()) {
            return false;
        }
        NickHideManager nickHide = plugin.getNickHideManager();
        if (nickHide != null && !nickHide.canSeeHiddenNametag(viewer.playerId(), playerId)) {
            return false;
        }
        if (!manager.passesExternalVisibility(viewer.playerId(), player)) {
            return false;
        }
        if (!self.sameWorld(viewer.worldId())) {
            return false;
        }
        double maxDistSq = (double) visibilityDistance * visibilityDistance;
        return viewer.distanceSquared(self.x(), self.y(), self.z()) < maxDistSq;
    }

    public void forgetViewer(UUID viewerId) {
        if (viewerId == null) {
            return;
        }
        viewers.remove(viewerId);
        display.forget(viewerId);
        lastVisual.remove(viewerId);
        mountHash.remove(viewerId);
    }

    public boolean presentTo(Player viewer) {
        return presentTo(manager.snapshots().get(viewer));
    }

    public boolean presentTo(RegionSnapshot viewer) {
        if (disposed || viewer == null || !canShowTo(viewer)) {
            return false;
        }
        if (viewers.contains(viewer.playerId()) && display.isSpawnedFor(viewer.playerId())) {
            return false;
        }
        return show(viewer);
    }

    public void show(Player viewer) {
        if (viewer == null) {
            return;
        }
        RegionSnapshot snapshot = manager.snapshots().get(viewer.getUniqueId());
        if (snapshot != null) {
            show(snapshot);
        }
    }

    public boolean show(RegionSnapshot viewer) {
        if (disposed || viewer == null || !viewer.online()) {
            return false;
        }
        if (hideSelf && playerId.equals(viewer.playerId())) {
            return false;
        }
        // Revalida com o snapshot mais novo: o viewer pode ter saído/trocado de mundo
        // entre o agendamento e a execução desta task.
        RegionSnapshot latest = manager.snapshots().get(viewer.playerId());
        if (latest == null || !canShowTo(latest)) {
            return false;
        }
        Player viewerPlayer = Bukkit.getPlayer(latest.playerId());
        if (viewerPlayer == null) {
            return false;
        }
        refreshEntityIdentity();
        viewers.add(latest.playerId());
        updateViewer(viewerPlayer, latest);
        return true;
    }

    public void hide(Player viewer) {
        if (viewer != null) {
            hide(viewer.getUniqueId());
        }
    }

    public void hide(UUID viewerId) {
        if (viewerId == null) {
            return;
        }
        viewers.remove(viewerId);
        Player viewer = Bukkit.getPlayer(viewerId);
        if (viewer != null) {
            display.despawn(viewer, player);
        } else {
            display.forget(viewerId);
        }
        lastVisual.remove(viewerId);
        mountHash.remove(viewerId);
    }

    public void update(Player viewer) {
        if (disposed || viewer == null) {
            return;
        }
        RegionSnapshot snapshot = manager.snapshots().get(viewer.getUniqueId());
        if (snapshot == null || !canShowTo(snapshot)) {
            return;
        }
        refreshEntityIdentity();
        viewers.add(snapshot.playerId());
        updateViewer(viewer, snapshot);
    }

    /** Deve rodar na região dona. */
    private void updateViewer(Player viewer, RegionSnapshot snapshot) {
        if (disposed || viewer == null || snapshot == null || !player.isOnline()) {
            return;
        }
        if (canShowTo(snapshot, manager.snapshots().get(playerId)) == false) {
            return;
        }
        refreshEntityIdentity();
        RegionSnapshot self = manager.snapshots().get(playerId);
        if (self != null) {
            this.sneaking = self.sneaking();
        }
        placeAboveHead();

        boolean first = !display.isSpawnedFor(snapshot.playerId());
        if (first) {
            writeVisual(viewer, snapshot);
            display.setSeeThrough(!sneaking && config().isSeeThrough());
            display.spawn(viewer);
            display.update(viewer);
            if (!display.mount(player, viewer)) {
                // Veículo inválido no mesmo tick: não deixa display flutuando.
                hide(snapshot.playerId());
                return;
            }
            mountHash.put(snapshot.playerId(), passengerHash());
            return;
        }

        if (writeVisual(viewer, snapshot)) {
            display.setSeeThrough(!sneaking && config().isSeeThrough());
            display.update(viewer);
        }

        int currentHash = passengerHash();
        Integer lastHash = mountHash.get(snapshot.playerId());
        if (lastHash == null || lastHash != currentHash) {
            if (!display.mount(player, viewer)) {
                hide(snapshot.playerId());
                return;
            }
            mountHash.put(snapshot.playerId(), currentHash);
        }
    }

    /**
     * Tick curto: apenas posiciona, revalida viewers conhecidos e remonta quando o
     * conjunto de passageiros do veículo mudou. Não roda PAPI.
     */
    public boolean tick() {
        if (disposed || !player.isOnline()) {
            return false;
        }
        RegionSnapshot self = manager.captureSnapshot(player);
        if (self == null) {
            return false;
        }
        refreshEntityIdentity();
        boolean sneakChanged = this.sneaking != self.sneaking();
        this.sneaking = self.sneaking();
        if (!self.online() || self.dead()) {
            hideForAll();
            return false;
        }
        placeAboveHead();

        int hash = passengerHash();
        for (UUID viewerId : List.copyOf(viewers)) {
            RegionSnapshot viewer = manager.snapshots().get(viewerId);
            if (viewer == null || !canShowTo(viewer, self)) {
                hide(viewerId);
                continue;
            }
            Integer lastHash = mountHash.get(viewerId);
            if (lastHash == null || lastHash != hash) {
                Player viewerPlayer = Bukkit.getPlayer(viewerId);
                if (viewerPlayer == null) {
                    forgetViewer(viewerId);
                    continue;
                }
                if (!display.mount(player, viewerPlayer)) {
                    hide(viewerId);
                    continue;
                }
                mountHash.put(viewerId, hash);
            }
        }

        // Auto-cura: displays spawnados mas fora de `viewers` (ex.: untrack perdido)
        // são destruídos na região dona.
        for (UUID viewerId : display.spawnedViewers()) {
            if (viewers.contains(viewerId)) {
                continue;
            }
            mountHash.remove(viewerId);
            lastVisual.remove(viewerId);
            Player viewerPlayer = Bukkit.getPlayer(viewerId);
            if (viewerPlayer != null) {
                display.despawn(viewerPlayer, player);
            } else {
                display.forget(viewerId);
            }
        }

        // Convergência: se o evento de sneak foi perdido/atrasado, aplica o estado real.
        if (sneakChanged && !viewers.isEmpty()) {
            updateSeeThrough();
        }
        return true;
    }

    /** Remove e re-spawna todos os viewers (respawning/troca de entity id). */
    public void resetViewers() {
        hideForAll();
        mountHash.clear();
        lastVisual.clear();
    }

    /**
     * Se o ServerPlayer foi recriado (respawn), o entity id muda e o mount antigo
     * deixa de valer. Limpa o hash para forçar re-mount com o novo id.
     */
    private boolean refreshEntityIdentity() {
        int entityId = player.getEntityId();
        if (entityId == lastEntityId) {
            return false;
        }
        lastEntityId = entityId;
        mountHash.clear();
        manager.reindexEntity(player);
        return true;
    }

    /** Ciclo lento orçado do scheduler: tick curto + sweep de visibilidade. */
    public void lightTick(int visibilityBudget) {
        if (disposed) {
            return;
        }
        if (tick()) {
            sweepVisibility(visibilityBudget);
        }
    }

    /** Compatibilidade: light tick + refresh de texto no mesmo ciclo. */
    public void tickCycle(int visibilityBudget, int textBudget) {
        lightTick(visibilityBudget);
        refreshTexts(textBudget);
    }

    /**
     * Verifica uma fatia dos jogadores conhecidos por ciclo (sem ler {@code Player} alheio),
     * garantindo que aproximações/afastamentos sejam aplicados mesmo sem eventos de track.
     */
    public void sweepVisibility(int budget) {
        if (disposed || budget <= 0) {
            return;
        }
        RegionSnapshot self = manager.snapshots().get(playerId);
        if (self == null) {
            return;
        }
        List<RegionSnapshot> all = new ArrayList<>(manager.snapshots().all());
        int size = all.size();
        if (size == 0) {
            return;
        }
        int steps = Math.min(budget, size);
        for (int i = 0; i < steps; i++) {
            RegionSnapshot candidate = all.get(Math.floorMod(sweepCursor++, size));
            if (candidate.playerId().equals(playerId)) {
                continue;
            }
            boolean viewing = viewers.contains(candidate.playerId());
            boolean visible = canShowTo(candidate, self);
            if (visible) {
                if (!viewing) {
                    show(candidate);
                }
            } else if (viewing) {
                hide(candidate.playerId());
            }
        }
    }

    /** Reavalia um único viewer (após teleporte / troca de mundo). */
    public void refreshViewer(UUID viewerId) {
        if (disposed || viewerId == null) {
            return;
        }
        RegionSnapshot self = manager.snapshots().get(playerId);
        RegionSnapshot viewer = manager.snapshots().get(viewerId);
        if (self == null || viewer == null || !canShowTo(viewer, self)) {
            if (viewers.contains(viewerId)) {
                hide(viewerId);
            }
            return;
        }
        if (!viewers.contains(viewerId) || !display.isSpawnedFor(viewerId)) {
            show(viewer);
            return;
        }
        Player viewerPlayer = Bukkit.getPlayer(viewerId);
        if (viewerPlayer != null) {
            refreshTextIfChanged(viewerPlayer, viewer);
        }
    }

    /**
     * Chamado quando o jogador aperta ou solta o Shift (região dona).
     */
    public void onSneakToggle(boolean isSneaking) {
        if (disposed) {
            return;
        }
        // O evento roda na região dona e já traz o NOVO estado. Não sobrescrever com
        // o snapshot (player.isSneaking() ainda pode estar no estado antigo).
        this.sneaking = isSneaking;
        updateSeeThrough();
    }

    /**
     * Atualiza o see-through e envia metadata para quem está vendo a tag.
     */
    public void updateSeeThrough() {
        if (disposed) {
            return;
        }
        boolean seeThrough = !sneaking && config().isSeeThrough();
        display.setSeeThrough(seeThrough);
        for (UUID viewerId : viewers) {
            Player viewer = Bukkit.getPlayer(viewerId);
            if (viewer != null && display.isSpawnedFor(viewerId)) {
                display.update(viewer);
            }
        }
    }

    /** Compatibilidade — antes fazia varredura O(n²); agora é só o tick curto. */
    public void followAllViewers() {
        tick();
    }

    public void teleportForAll() {
        tick();
    }

    public void syncPositionForViewers() {
        tick();
    }

    /** Hot path: reutiliza a Location, sem clone. */
    private void placeAboveHead() {
        Location current = player.getLocation();
        tickLocation.setWorld(current.getWorld());
        tickLocation.setX(current.getX());
        tickLocation.setY(current.getY() + 1.8);
        tickLocation.setZ(current.getZ());
        tickLocation.setYaw(current.getYaw());
        tickLocation.setPitch(current.getPitch());
        display.copyLocationFrom(tickLocation);
    }

    private int passengerHash() {
        int hash = 1;
        for (Entity passenger : player.getPassengers()) {
            hash = 31 * hash + passenger.getEntityId();
        }
        return hash;
    }

    private NametagConfig config() {
        return plugin.config().getNametagConfig();
    }

    private boolean writeVisual(Player viewer, RegionSnapshot viewerSnapshot) {
        NametagConfig serverConfig = config();
        String contentKey = buildContentKey(viewerSnapshot);
        boolean shadow = viewerSnapshot != null && viewerSnapshot.nametagTextShadowEnabled();
        boolean empty = contentKey.isEmpty();
        int background = empty ? 0 : resolveBackgroundForViewer(viewerSnapshot, serverConfig);
        float translationY = resolveTranslationY(viewerSnapshot, serverConfig);
        Visual visual = new Visual(contentKey, shadow, background, translationY);
        UUID viewerId = viewer.getUniqueId();
        Visual previous = lastVisual.get(viewerId);
        if (visual.equals(previous)) {
            return false;
        }
        lastVisual.put(viewerId, visual);
        // MiniMessage só roda quando o conteúdo/estilo realmente mudou.
        Component text = empty ? Component.empty() : composeDisplay(contentKey);
        display.setViewerVisual(viewer, text, background, shadow);
        display.setViewerTranslation(viewer, resolveTranslation(viewerSnapshot, serverConfig));
        return true;
    }

    private Vector3f resolveTranslation(RegionSnapshot viewerSnapshot, NametagConfig config) {
        Vector base = config.getTranslation();
        return new Vector3f(
                (float) base.getX(),
                resolveTranslationY(viewerSnapshot, config),
                (float) base.getZ()
        );
    }

    private float resolveTranslationY(RegionSnapshot viewerSnapshot, NametagConfig config) {
        double y = config.getTranslation().getY();
        if (viewerSnapshot != null && viewerSnapshot.bedrock()) {
            y += config.getBedrockTranslationY();
        }
        return (float) y;
    }

    private String buildContentKey(RegionSnapshot viewerSnapshot) {
        NickHideManager nickHide = plugin.getNickHideManager();
        NickHideMode hideMode = nickHide == null ? NickHideMode.OFF : nickHide.getMode(playerId);
        String playerToken = formatPlayerToken(viewerSnapshot, hideMode);
        if (hideMode == NickHideMode.OBFUSCATED) {
            boolean adminView = viewerSnapshot != null && viewerSnapshot.seeObfuscatedName();
            boolean hideRank = plugin.config().getNickHideConfig().isHideRankOnObfuscated();
            if (adminView || hideRank) {
                return playerToken;
            }
        }

        Player viewerPlayer = viewerSnapshot == null ? null : Bukkit.getPlayer(viewerSnapshot.playerId());
        List<String> sourceLines = manager.getLinesFor(playerId);
        String voiceIcon = viewerPlayer == null ? "" : VoiceChatBridge.iconFor(viewerPlayer, player);
        StringBuilder key = new StringBuilder(128);
        for (String line : sourceLines) {
            String modified = line.replace("{player}", playerToken);
            modified = modified.replace("{voiceicon}", voiceIcon);
            modified = VoiceIconService.applyAtvcIconPlaceholders(modified, voiceIcon);
            if (viewerPlayer != null) {
                modified = PlaceholderHelper.apply(viewerPlayer, player, modified);
            }
            if (!modified.isBlank()) {
                if (!key.isEmpty()) {
                    key.append('\n');
                }
                key.append(modified.trim());
            }
        }
        return key.toString();
    }

    private Component composeDisplay(String contentKey) {
        String[] lines = contentKey.split("\n", -1);
        List<Component> components = new ArrayList<>(lines.length);
        for (String line : lines) {
            if (line.isBlank()) {
                continue;
            }
            components.add(ComponentUtils.format(line));
        }
        if (components.isEmpty()) {
            return Component.empty();
        }
        return components.size() == 1 ? components.getFirst() : ComponentUtils.join(components);
    }

    public void refreshTextIfChanged(Player viewer) {
        if (disposed || viewer == null) {
            return;
        }
        refreshTextIfChanged(viewer, manager.snapshots().get(viewer));
    }

    private void refreshTextIfChanged(Player viewer, RegionSnapshot viewerSnapshot) {
        if (disposed || viewer == null || viewerSnapshot == null) {
            return;
        }
        if (!viewers.contains(viewerSnapshot.playerId()) || !display.isSpawnedFor(viewerSnapshot.playerId())) {
            return;
        }
        if (writeVisual(viewer, viewerSnapshot)) {
            display.update(viewer);
        }
    }

    /** Refresh lento orçado por ciclo. */
    public void refreshTexts(int max) {
        if (disposed || max <= 0 || viewers.isEmpty()) {
            return;
        }
        UUID[] ids = viewers.toArray(UUID[]::new);
        int steps = Math.min(max, ids.length);
        for (int i = 0; i < steps; i++) {
            UUID viewerId = ids[Math.floorMod(textCursor++, ids.length)];
            RegionSnapshot viewerSnapshot = manager.snapshots().get(viewerId);
            Player viewer = Bukkit.getPlayer(viewerId);
            if (viewer != null && viewerSnapshot != null && viewers.contains(viewerId)) {
                refreshTextIfChanged(viewer, viewerSnapshot);
            }
        }
    }

    public void refreshAllViewerTextsIfChanged() {
        if (disposed) {
            return;
        }
        for (UUID viewerId : List.copyOf(viewers)) {
            Player viewer = Bukkit.getPlayer(viewerId);
            RegionSnapshot viewerSnapshot = manager.snapshots().get(viewerId);
            if (viewer != null && viewerSnapshot != null) {
                refreshTextIfChanged(viewer, viewerSnapshot);
            }
        }
    }

    public void forceRefreshAllViewerTexts() {
        if (disposed) {
            return;
        }
        lastVisual.clear();
        refreshAllViewerTextsIfChanged();
    }

    private record Visual(String contentKey, boolean shadow, int background, float translationY) {}

    private String formatPlayerToken(RegionSnapshot viewerSnapshot, NickHideMode hideMode) {
        NickHideManager nickHide = plugin.getNickHideManager();
        if (hideMode != NickHideMode.OBFUSCATED && nickHide != null && !nickHide.isNickLineEnabled(playerId)) {
            return "";
        }
        String name = player.getName();
        boolean adminView = viewerSnapshot != null && viewerSnapshot.seeObfuscatedName();
        return switch (hideMode) {
            case OFF -> name;
            case OBFUSCATED -> {
                if (adminView) {
                    yield "§8" + name;
                }
                // Nunca coloca o nick real no metadata do TextDisplay: usa o fakeName.
                String hiddenName = nickHide == null ? name : nickHide.sortNameFor(playerId, name);
                yield "§k" + hiddenName + "§r";
            }
            case FULL_HIDDEN -> name;
        };
    }

    private static int resolveBackgroundForViewer(RegionSnapshot viewerSnapshot, NametagConfig serverConfig) {
        if (viewerSnapshot == null || !viewerSnapshot.nametagBackgroundEnabled()) {
            return 0;
        }
        return resolveBackground(serverConfig.getBackground());
    }

    private static int resolveBackground(String background) {
        if (background == null || background.equalsIgnoreCase("default")) {
            return TextDisplayDefaults.BACKGROUND;
        }
        if (background.equalsIgnoreCase("transparent")) {
            return 0;
        }
        String hex = background.startsWith("#") ? background.substring(1) : background;
        try {
            Color color = Color.fromARGB((int) Long.parseLong(hex, 16));
            if (hex.length() == 6) {
                color = color.setAlpha(255);
            }
            return color.asARGB();
        } catch (NumberFormatException e) {
            // Config inválida não deve derrubar o tick das tags.
            return TextDisplayDefaults.BACKGROUND;
        }
    }
}
