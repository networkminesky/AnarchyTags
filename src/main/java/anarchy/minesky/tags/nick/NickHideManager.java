package anarchy.minesky.tags.nick;

import anarchy.minesky.tags.AnarchyTags;
import anarchy.minesky.tags.config.NickHideConfig;
import anarchy.minesky.tags.nametags.Nametag;
import anarchy.minesky.tags.nametags.NametagManager;
import anarchy.minesky.tags.utils.TagChatTheme;
import com.destroystokyo.paper.profile.PlayerProfile;
import com.destroystokyo.paper.profile.ProfileProperty;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Gerencia o nick ofuscado ({@code &k}) e o modo invisível.
 *
 * <p>Regras de thread (Folia):</p>
 * <ul>
 *     <li>Somente a região dona do jogador pode ler/mutar estado do {@code Player}
 *     (skin, permissões, nametag). Operações disparadas de outra região usam
 *     {@code player.getScheduler()}.</li>
 *     <li>Os mapas internos são {@link ConcurrentHashMap}; {@link QuotaRuntime} expõe
 *     apenas métodos sincronizados para garantir visibilidade e consistência.</li>
 *     <li>Nada aqui agenda tasks durante o shutdown: {@link #stop()} detecta
 *     {@code plugin.isEnabled() == false} e apenas grava as cotas de forma síncrona.</li>
 * </ul>
 */
public final class NickHideManager {

    public static final String PERM_OBFUSCATED = "anarchytags.nick.ofuscado";
    public static final String PERM_OBFUSCATED_VIEW = "anarchytags.nick.ofuscado.view";
    public static final String PERM_INVISIBLE = "anarchytags.nick.invisible";
    public static final String PERM_INVISIBLE_OTHERS = "anarchytags.nick.invisible.others";

    private static final String STEVE_TEXTURE =
            "eyJ0aW1lc3RhbXAiOjAsInByb2ZpbGVJZCI6Ijg2NjdiYTcxLWI4NWEtNDAwNC1hZjAzLTQ1OTkzOGQ1MzEzZSIsInByb2ZpbGVOYW1lIjoiU3RldmUifQ==";

    private final AnarchyTags plugin;
    private final NickHideStorage storage;
    private final Map<UUID, NickHideMode> active = new ConcurrentHashMap<>();
    private final Map<UUID, Boolean> nickLineEnabled = new ConcurrentHashMap<>();
    private final Map<UUID, PlayerProfile> savedProfiles = new ConcurrentHashMap<>();
    private final Map<UUID, QuotaRuntime> quotas = new ConcurrentHashMap<>();
    /** Cache da cota diária resolvida por LuckPerms — evita consultar grupos a cada tick. */
    private final Map<UUID, Long> durationCache = new ConcurrentHashMap<>();

    private volatile ScheduledTask quotaTask;
    private int persistTicks;

    public NickHideManager(AnarchyTags plugin) {
        this.plugin = plugin;
        this.storage = new NickHideStorage(plugin);
        storage.load();
    }

    public void start() {
        cancelTicker();
        persistTicks = 0;
        durationCache.clear();
        if (!plugin.isEnabled()) {
            return;
        }
        try {
            quotaTask = Bukkit.getGlobalRegionScheduler().runAtFixedRate(
                    plugin,
                    scheduled -> tickQuotas(),
                    20L,
                    20L
            );
        } catch (RuntimeException e) {
            quotaTask = null;
            plugin.getLogger().warning("Não foi possível agendar o ticker de cotas de nick-hide: " + e.getMessage());
        }
    }

    /**
     * Recarrega caches dependentes de config. Seguro em runtime (plugin habilitado).
     */
    public void reload() {
        durationCache.clear();
        if (plugin.isEnabled()) {
            start();
        }
    }

    /**
     * Encerra o gerenciador.
     *
     * <ul>
     *     <li><b>Reload</b> ({@code plugin.isEnabled()}): restaura skins na região dona via
     *     {@code player.getScheduler()}; o perfil salvo só é removido dentro da task (ou no
     *     callback {@code retired}).</li>
     *     <li><b>Shutdown</b> ({@code onDisable}): não agenda nenhuma task; grava todas as
     *     cotas em memória e faz flush síncrono do arquivo.</li>
     * </ul>
     */
    public void stop() {
        cancelTicker();
        try {
            if (plugin.isEnabled()) {
                stopForReload();
            } else {
                stopForShutdown();
            }
        } finally {
            durationCache.clear();
        }
    }

    public NickHideMode getMode(Player player) {
        if (player == null) {
            return NickHideMode.OFF;
        }
        return getMode(player.getUniqueId());
    }

    public NickHideMode getMode(UUID playerId) {
        if (playerId == null) {
            return NickHideMode.OFF;
        }
        NickHideMode mode = active.get(playerId);
        return mode == null ? NickHideMode.OFF : mode;
    }

    public boolean isNickLineEnabled(Player player) {
        if (player == null) {
            return true;
        }
        return isNickLineEnabled(player.getUniqueId());
    }

    /** Thread-safe: lê apenas o mapa por UUID. */
    public boolean isNickLineEnabled(UUID playerId) {
        if (playerId == null) {
            return true;
        }
        return nickLineEnabled.getOrDefault(playerId, true);
    }

    public boolean isHidden(Player player) {
        return getMode(player) != NickHideMode.OFF;
    }

    public boolean canSeeHiddenNametag(Player viewer, Player target) {
        if (viewer == null || target == null) {
            return false;
        }
        return canSeeHiddenNametag(viewer.getUniqueId(), target.getUniqueId());
    }

    /** Thread-safe: lê apenas o mapa de modos por UUID. */
    public boolean canSeeHiddenNametag(UUID viewerId, UUID targetId) {
        if (viewerId == null || targetId == null) {
            return false;
        }
        return getMode(targetId) != NickHideMode.FULL_HIDDEN;
    }

    /** Executa na região dona do jogador (chamado pelo {@code NametagManager#startJoin}). */
    public void restoreOnJoin(Player player) {
        if (player == null) {
            return;
        }
        UUID id = player.getUniqueId();
        durationCache.put(id, plugin.config().getNickHideConfig().durationMillisFor(player));

        NickHideMode stored = storage.readMode(id);
        if (stored == NickHideMode.FULL_HIDDEN && !player.hasPermission(PERM_INVISIBLE)) {
            stored = NickHideMode.OFF;
            storage.writeMode(id, NickHideMode.OFF);
        }
        boolean nickLine = storage.readNickLineEnabled(id);
        nickLineEnabled.put(id, nickLine);

        loadQuota(id);
        if (stored == NickHideMode.OBFUSCATED && remainingMillis(player) <= 0) {
            stored = NickHideMode.OFF;
            storage.writeMode(id, NickHideMode.OFF);
        }

        if (stored == NickHideMode.OFF) {
            active.remove(id);
        } else {
            active.put(id, stored);
        }
        if (stored == NickHideMode.OBFUSCATED) {
            beginObfuscatedSession(id);
        }
        if (stored != NickHideMode.OFF || !nickLine) {
            scheduleOnOwner(player, () -> applyVisualState(player, false));
        }
    }

    public NickHideToggleResult toggleObfuscated(Player player) {
        if (player == null || !player.isOnline() || !player.hasPermission(PERM_OBFUSCATED)) {
            return NickHideToggleResult.DENIED;
        }
        NickHideMode current = getMode(player);
        if (current == NickHideMode.FULL_HIDDEN) {
            return NickHideToggleResult.FULL_HIDDEN;
        }
        if (current == NickHideMode.OBFUSCATED) {
            return setMode(player, NickHideMode.OFF) ? NickHideToggleResult.DISABLED : NickHideToggleResult.DENIED;
        }
        loadQuota(player.getUniqueId());
        if (remainingMillis(player) <= 0) {
            return NickHideToggleResult.QUOTA_EXHAUSTED;
        }
        if (!setMode(player, NickHideMode.OBFUSCATED)) {
            return NickHideToggleResult.DENIED;
        }
        maybeWarn(player);
        return NickHideToggleResult.ENABLED;
    }

    public boolean toggleNickLine(Player player) {
        if (player == null) {
            return false;
        }
        UUID id = player.getUniqueId();
        boolean next = !nickLineEnabled.getOrDefault(id, true);
        nickLineEnabled.put(id, next);
        storage.writeNickLineEnabled(id, next);
        scheduleOnOwner(player, () -> applyVisualState(player, true));
        return next;
    }

    /**
     * Compatibilidade: retorna apenas se o toggle foi aceito. Prefira
     * {@link #toggleInvisibleMode(Player, Player)} para saber o novo estado.
     */
    public boolean toggleInvisible(Player actor, Player target) {
        return toggleInvisibleMode(actor, target) != null;
    }

    /**
     * Alterna o modo invisível de {@code target}.
     *
     * @return o novo modo, ou {@code null} se negado/sem permissão.
     *         A mutação em si é sempre executada na região dona do {@code target}.
     */
    public NickHideMode toggleInvisibleMode(Player actor, Player target) {
        if (actor == null || target == null) {
            return null;
        }
        UUID actorId = actor.getUniqueId();
        UUID targetId = target.getUniqueId();
        boolean self = actorId.equals(targetId);
        NickHideMode next = nextInvisibleMode(targetId);

        if (self) {
            if (!actor.hasPermission(PERM_INVISIBLE)) {
                return null;
            }
            if (!actor.isOnline()) {
                return null;
            }
            if (next == NickHideMode.FULL_HIDDEN && !actor.hasPermission(PERM_INVISIBLE)) {
                return null;
            }
            applyMode(actor, next);
            return next;
        }

        if (!actor.hasPermission(PERM_INVISIBLE_OTHERS)) {
            return null;
        }
        if (!scheduleOnOwner(target, () -> {
            if (!plugin.isEnabled() || !target.isOnline()) {
                return;
            }
            if (next == NickHideMode.FULL_HIDDEN && !target.hasPermission(PERM_INVISIBLE)) {
                return;
            }
            applyMode(target, next);
        })) {
            return null;
        }
        return next;
    }

    /**
     * Define o modo diretamente. Deve ser chamado na região dona do jogador.
     */
    public boolean setMode(Player player, NickHideMode mode) {
        if (player == null || !player.isOnline() || mode == null) {
            return false;
        }
        if (mode == NickHideMode.FULL_HIDDEN && !player.hasPermission(PERM_INVISIBLE)) {
            return false;
        }
        applyMode(player, mode);
        return true;
    }

    public long remainingMillis(Player player) {
        if (player == null) {
            return 0L;
        }
        long quota = durationFor(player);
        if (plugin.config().getNickHideConfig().isUnlimited(quota)) {
            return quota;
        }
        QuotaRuntime runtime = loadQuota(player.getUniqueId());
        long used = runtime == null ? 0L : runtime.usedIncludingSession();
        return Math.max(0L, quota - used);
    }

    public boolean isUnlimited(Player player) {
        if (player == null) {
            return false;
        }
        return plugin.config().getNickHideConfig().isUnlimited(durationFor(player));
    }

    public static String formatDuration(long millis) {
        long totalSeconds = Math.max(0L, millis / 1000L);
        long hours = totalSeconds / 3600L;
        long minutes = (totalSeconds % 3600L) / 60L;
        long seconds = totalSeconds % 60L;
        if (hours > 0) {
            return hours + "h " + minutes + "m " + seconds + "s";
        }
        if (minutes > 0) {
            return minutes + "m " + seconds + "s";
        }
        return seconds + "s";
    }

    /** Chamado na região dona do jogador durante o quit. */
    public void onQuit(Player player) {
        if (player == null) {
            return;
        }
        UUID id = player.getUniqueId();
        if (getMode(id) == NickHideMode.OBFUSCATED) {
            endObfuscatedSession(id, true);
        } else {
            flushQuota(id, true);
        }
        savedProfiles.remove(id);
        active.remove(id);
        nickLineEnabled.remove(id);
        quotas.remove(id);
        durationCache.remove(id);
    }

    private NickHideMode nextInvisibleMode(UUID targetId) {
        return getMode(targetId) == NickHideMode.FULL_HIDDEN
                ? NickHideMode.OFF
                : NickHideMode.FULL_HIDDEN;
    }

    /** Deve rodar na região dona do jogador. */
    private void applyMode(Player player, NickHideMode mode) {
        UUID id = player.getUniqueId();
        NickHideMode previous = getMode(id);
        if (previous == NickHideMode.OBFUSCATED && mode != NickHideMode.OBFUSCATED) {
            endObfuscatedSession(id, true);
        }
        if (mode == NickHideMode.OFF) {
            active.remove(id);
            storage.writeMode(id, NickHideMode.OFF);
        } else {
            active.put(id, mode);
            storage.writeMode(id, mode);
        }
        if (mode == NickHideMode.OBFUSCATED) {
            beginObfuscatedSession(id);
        }
        scheduleOnOwner(player, () -> applyVisualState(player, true));
    }

    /** Deve rodar na região dona do jogador. */
    private void applyVisualState(Player player, boolean refreshOthers) {
        if (!plugin.isEnabled() || !player.isOnline()) {
            return;
        }
        NickHideMode mode = getMode(player);
        applySkinForMode(player, mode);

        NametagManager manager = plugin.getNametagManager();
        if (manager == null) {
            return;
        }
        Nametag own = manager.get(player);
        boolean packetsReady = manager.isPacketsReady(player);

        if (own != null) {
            if (mode == NickHideMode.FULL_HIDDEN) {
                own.hideForAll();
            } else if (packetsReady) {
                own.updateVisibility(24);
            }
            if (packetsReady) {
                own.invalidateVisuals();
                own.refreshAllViewerTextsIfChanged();
            }
        }

        if (refreshOthers && packetsReady) {
            UUID playerId = player.getUniqueId();
            for (Nametag tag : manager.getAll()) {
                Player owner = tag.getPlayer();
                if (owner == null || playerId.equals(owner.getUniqueId())) {
                    continue;
                }
                // Só a região dona do outro jogador muta o ClientTextDisplay dele.
                scheduleOnOwner(owner, () -> {
                    if (!plugin.isEnabled()) {
                        return;
                    }
                    if (tag.getViewers().contains(playerId)) {
                        tag.invalidateVisual(playerId);
                        tag.refreshTextIfChanged(player);
                    } else {
                        tag.presentTo(player);
                    }
                });
            }
        }

        manager.tabOrder().recompute(player);
        manager.refreshVisibilityFor(player);
    }

    /** Deve rodar na região dona do jogador. */
    private void applySkinForMode(Player player, NickHideMode mode) {
        if (mode == NickHideMode.OFF) {
            restoreSkin(player);
        } else if (mode == NickHideMode.OBFUSCATED) {
            savedProfiles.computeIfAbsent(player.getUniqueId(), id -> copyProfile(player.getPlayerProfile()));
            applySteveSkin(player);
        }
    }

    private void tickQuotas() {
        if (!plugin.isEnabled()) {
            return;
        }
        persistTicks++;
        boolean persist = persistTicks >= 10;
        if (persist) {
            persistTicks = 0;
        }
        for (UUID id : new ArrayList<>(active.keySet())) {
            if (getMode(id) != NickHideMode.OBFUSCATED) {
                continue;
            }
            Player player = Bukkit.getPlayer(id);
            if (player == null) {
                continue;
            }
            scheduleOnOwner(player, () -> tickObfuscated(player, persist));
        }
    }

    /** Deve rodar na região dona do jogador. */
    private void tickObfuscated(Player player, boolean persist) {
        if (!player.isOnline() || getMode(player) != NickHideMode.OBFUSCATED) {
            return;
        }
        loadQuota(player.getUniqueId());
        long remaining = remainingMillis(player);
        if (remaining <= 0) {
            expireObfuscated(player);
            return;
        }
        maybeWarn(player);
        if (persist) {
            flushQuota(player.getUniqueId(), false);
        }
    }

    /** Deve rodar na região dona do jogador. */
    private void expireObfuscated(Player player) {
        setMode(player, NickHideMode.OFF);
        player.sendMessage(TagChatTheme.danger("Tempo esgotado", "Nick ofuscado encerrado por hoje"));
    }

    /** Deve rodar na região dona do jogador. */
    private void maybeWarn(Player player) {
        NickHideConfig config = plugin.config().getNickHideConfig();
        long warnAt = config.getWarnRemainingMillis();
        if (warnAt <= 0 || isUnlimited(player)) {
            return;
        }
        QuotaRuntime runtime = quotas.get(player.getUniqueId());
        if (runtime == null) {
            return;
        }
        long remaining = remainingMillis(player);
        if (remaining > warnAt) {
            return;
        }
        if (!runtime.markWarned()) {
            return;
        }
        flushQuota(player.getUniqueId(), true);
        player.sendMessage(TagChatTheme.warningWithTime(
                "Restam ",
                formatDuration(remaining),
                " de nick ofuscado"
        ));
    }

    private void beginObfuscatedSession(UUID id) {
        QuotaRuntime runtime = loadQuota(id);
        if (runtime != null) {
            runtime.startSession();
        }
    }

    private void endObfuscatedSession(UUID id, boolean persist) {
        QuotaRuntime runtime = quotas.get(id);
        if (runtime == null) {
            return;
        }
        runtime.endSession();
        if (persist) {
            flushQuota(id, true);
        }
    }

    /**
     * Carrega (uma única vez, de forma atômica) a cota do jogador e aplica o rollover diário.
     */
    private QuotaRuntime loadQuota(UUID id) {
        if (id == null) {
            return null;
        }
        QuotaRuntime runtime = quotas.computeIfAbsent(id, key -> {
            QuotaRuntime fresh = new QuotaRuntime();
            fresh.apply(storage.readQuota(key));
            return fresh;
        });
        if (runtime.rollover(LocalDate.now().toString())) {
            flushQuota(id, true);
        }
        return runtime;
    }

    private void flushQuota(UUID id, boolean forceWrite) {
        if (id == null) {
            return;
        }
        QuotaRuntime runtime = quotas.get(id);
        if (runtime == null) {
            return;
        }
        NickHideStorage.QuotaSnapshot snapshot = runtime.snapshot();
        if (!forceWrite && snapshot.isEmpty()) {
            return;
        }
        storage.writeQuota(id, snapshot);
    }

    private long durationFor(Player player) {
        NickHideConfig config = plugin.config().getNickHideConfig();
        if (player == null) {
            return config.durationMillisFor(null);
        }
        return durationCache.computeIfAbsent(player.getUniqueId(), id -> config.durationMillisFor(player));
    }

    /** Executa na região dona do jogador — sem leitura de estado alheio. */
    private void restoreSkin(Player player) {
        PlayerProfile saved = savedProfiles.remove(player.getUniqueId());
        if (saved != null) {
            player.setPlayerProfile(copyProfile(saved));
        }
    }

    private static void applySteveSkin(Player player) {
        PlayerProfile profile = Bukkit.createProfile(player.getUniqueId(), player.getName());
        profile.setProperty(new ProfileProperty("textures", STEVE_TEXTURE));
        player.setPlayerProfile(profile);
    }

    private static PlayerProfile copyProfile(PlayerProfile source) {
        PlayerProfile copy = Bukkit.createProfile(source.getUniqueId(), source.getName());
        Collection<ProfileProperty> properties = source.getProperties();
        if (properties != null) {
            for (ProfileProperty property : properties) {
                copy.setProperty(property);
            }
        }
        return copy;
    }

    private void cancelTicker() {
        ScheduledTask task = quotaTask;
        quotaTask = null;
        if (task != null) {
            try {
                task.cancel();
            } catch (RuntimeException ignored) {
                // Scheduler já encerrado (shutdown).
            }
        }
    }

    private boolean scheduleOnOwner(Player player, Runnable action) {
        if (player == null || action == null) {
            return false;
        }
        try {
            player.getScheduler().run(plugin, task -> {
                if (plugin.isEnabled()) {
                    action.run();
                }
            }, null);
            return true;
        } catch (RuntimeException e) {
            // Jogador removido / plugin desabilitando.
            return false;
        }
    }

    /** Reaplica a skin na região dona, mantendo o perfil salvo até a task rodar. */
    private void scheduleRestoreSkin(UUID id) {
        Player player = Bukkit.getPlayer(id);
        if (player == null) {
            savedProfiles.remove(id);
            return;
        }
        try {
            player.getScheduler().run(plugin, task -> {
                PlayerProfile saved = savedProfiles.remove(id);
                if (saved != null && player.isOnline()) {
                    player.setPlayerProfile(copyProfile(saved));
                }
            }, () -> savedProfiles.remove(id));
        } catch (RuntimeException e) {
            savedProfiles.remove(id);
        }
    }

    private void stopForReload() {
        for (UUID id : new ArrayList<>(active.keySet())) {
            NickHideMode mode = getMode(id);
            flushQuota(id, true);
            if (mode == NickHideMode.OBFUSCATED) {
                endObfuscatedSession(id, true);
                active.remove(id);
                storage.writeMode(id, NickHideMode.OFF);
                scheduleRestoreSkin(id);
            }
        }
    }

    private void stopForShutdown() {
        storage.beginBatch();
        try {
            for (Map.Entry<UUID, QuotaRuntime> entry : quotas.entrySet()) {
                QuotaRuntime runtime = entry.getValue();
                runtime.endSession();
                NickHideStorage.QuotaSnapshot snapshot = runtime.snapshot();
                if (!snapshot.isEmpty()) {
                    storage.writeQuota(entry.getKey(), snapshot);
                }
            }
        } finally {
            storage.flushSync();
        }
        savedProfiles.clear();
        active.clear();
        nickLineEnabled.clear();
        quotas.clear();
    }

    /**
     * Estado de cota de um jogador. Todos os acessos são sincronizados; os campos
     * nunca são lidos de forma parcial entre threads.
     */
    private static final class QuotaRuntime {

        private String day = "";
        private long usedMillis;
        private boolean warned;
        private long sessionStart;

        synchronized void apply(NickHideStorage.QuotaSnapshot snapshot) {
            this.day = snapshot == null || snapshot.day() == null ? "" : snapshot.day();
            this.usedMillis = snapshot == null ? 0L : Math.max(0L, snapshot.usedMillis());
            this.warned = snapshot != null && snapshot.warned();
            this.sessionStart = 0L;
        }

        /**
         * @return {@code true} se houve virada de dia e o estado foi resetado.
         */
        synchronized boolean rollover(String today) {
            if (today == null) {
                return false;
            }
            if (today.equals(day)) {
                return false;
            }
            day = today;
            usedMillis = 0L;
            warned = false;
            if (sessionStart != 0L) {
                sessionStart = System.currentTimeMillis();
            }
            return true;
        }

        synchronized void startSession() {
            if (sessionStart == 0L) {
                sessionStart = System.currentTimeMillis();
            }
        }

        synchronized void endSession() {
            if (sessionStart == 0L) {
                return;
            }
            usedMillis += Math.max(0L, System.currentTimeMillis() - sessionStart);
            sessionStart = 0L;
        }

        /**
         * @return {@code true} apenas na primeira chamada (marca o aviso como enviado).
         */
        synchronized boolean markWarned() {
            if (warned) {
                return false;
            }
            warned = true;
            return true;
        }

        synchronized long usedIncludingSession() {
            if (sessionStart <= 0L) {
                return usedMillis;
            }
            return usedMillis + Math.max(0L, System.currentTimeMillis() - sessionStart);
        }

        synchronized NickHideStorage.QuotaSnapshot snapshot() {
            return new NickHideStorage.QuotaSnapshot(day, usedIncludingSession(), warned);
        }
    }
}
