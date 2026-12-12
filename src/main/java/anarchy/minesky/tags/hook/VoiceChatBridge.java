package anarchy.minesky.tags.hook;

import anarchy.minesky.tags.AnarchyTags;
import anarchy.minesky.tags.config.NametagConfig;
import anarchy.minesky.tags.nametags.Nametag;
import anarchy.minesky.tags.util.FoliaTasks;
import anarchy.minesky.tags.utils.helpers.PlaceholderHelper;
import anarchy.minesky.tags.voice.VoiceIconService;
import anarchy.minesky.tags.voice.VoiceIconState;
import de.maxhenkel.voicechat.api.BukkitVoicechatService;
import de.maxhenkel.voicechat.api.VoicechatApi;
import de.maxhenkel.voicechat.api.VoicechatConnection;
import de.maxhenkel.voicechat.api.VoicechatPlugin;
import de.maxhenkel.voicechat.api.VoicechatServerApi;
import de.maxhenkel.voicechat.api.events.EventRegistration;
import de.maxhenkel.voicechat.api.events.JoinGroupEvent;
import de.maxhenkel.voicechat.api.events.LeaveGroupEvent;
import de.maxhenkel.voicechat.api.events.MicrophonePacketEvent;
import de.maxhenkel.voicechat.api.events.PlayerStateChangedEvent;
import de.maxhenkel.voicechat.api.events.VoicechatServerStartedEvent;
import de.maxhenkel.voicechat.api.events.VoiceDistanceEvent;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.lang.reflect.Method;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

public final class VoiceChatBridge implements VoicechatPlugin {

    /** TTL do placeholder externo (> tempo máximo de fala) para não consultar PAPI por pacote. */
    private static final long EXTERNAL_PLACEHOLDER_TTL_MS = 15_000L;

    private static VoiceChatBridge instance;
    private static final AtomicBoolean registered = new AtomicBoolean(false);
    private static volatile ScheduledTask registerTask;

    private final AnarchyTags plugin;
    private volatile VoicechatServerApi serverApi;
    private final Map<UUID, Long> talkingUntil = new ConcurrentHashMap<>();
    private final Map<UUID, Boolean> whispering = new ConcurrentHashMap<>();
    private final Map<UUID, String> lastIconKey = new ConcurrentHashMap<>();
    /** No máximo uma verificação de fim de fala pendente por UUID. */
    private final Map<UUID, ScheduledTask> talkEndTasks = new ConcurrentHashMap<>();
    private final Map<UUID, CachedExternalPlaceholder> externalPlaceholders = new ConcurrentHashMap<>();
    private final Set<UUID> externalRefreshQueued = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean voiceEventsRegistered = new AtomicBoolean(false);

    private VoiceChatBridge(AnarchyTags plugin) {
        this.plugin = plugin;
    }

    /**
     * Desregistra o addon (quando a API expõe {@code unregisterPlugin}), cancela tasks
     * pendentes e limpa todos os caches. Chame antes de zerar {@link #instance}.
     */
    public static void shutdown() {
        VoiceChatBridge current = instance;
        if (current != null) {
            current.shutdownInternal();
        }
        instance = null;
        registered.set(false);
        ScheduledTask task = registerTask;
        registerTask = null;
        if (task != null) {
            try {
                task.cancel();
            } catch (RuntimeException ignored) {
                // Scheduler já encerrado.
            }
        }
    }

    private void shutdownInternal() {
        unregisterFromService();
        for (ScheduledTask scheduled : talkEndTasks.values()) {
            if (scheduled == null) {
                continue;
            }
            try {
                scheduled.cancel();
            } catch (RuntimeException ignored) {
                // Scheduler já encerrado.
            }
        }
        talkEndTasks.clear();
        talkingUntil.clear();
        whispering.clear();
        lastIconKey.clear();
        externalPlaceholders.clear();
        externalRefreshQueued.clear();
        voiceEventsRegistered.set(false);
        serverApi = null;
    }

    /**
     * A voicechat-api 2.6.25 só expõe {@code registerPlugin}; a implementação do plugin
     * pode ter {@code unregisterPlugin}. Tentamos por reflexão e, se não existir,
     * apenas limpamos o estado (o servidor está encerrando/reiniciando o plugin).
     */
    private void unregisterFromService() {
        try {
            BukkitVoicechatService service = Bukkit.getServicesManager().load(BukkitVoicechatService.class);
            if (service == null) {
                return;
            }
            Method method;
            try {
                method = service.getClass().getMethod("unregisterPlugin", VoicechatPlugin.class);
            } catch (NoSuchMethodException ignored) {
                return;
            }
            method.invoke(service, this);
        } catch (Throwable ignored) {
            // API sem unregister ou serviço indisponível.
        }
    }

    public static void scheduleRegister(AnarchyTags plugin) {
        if (plugin == null || !plugin.isEnabled()) {
            return;
        }
        tryRegister(plugin);
        if (registerTask != null) {
            return;
        }
        try {
            registerTask = Bukkit.getGlobalRegionScheduler().runAtFixedRate(plugin, task -> {
                if (!plugin.isEnabled()) {
                    task.cancel();
                    registerTask = null;
                    return;
                }
                if (!Bukkit.getPluginManager().isPluginEnabled("voicechat")) {
                    return;
                }
                tryRegister(plugin);
                if (instance != null) {
                    instance.ensureServerApi();
                }
                if (registered.get() && instance != null && instance.serverApi != null) {
                    task.cancel();
                    registerTask = null;
                }
            }, 40L, 40L);
        } catch (RuntimeException e) {
            registerTask = null;
            plugin.getLogger().warning("Não foi possível agendar o registro do VoiceChat: " + e.getMessage());
        }
    }

    public static void tryRegister(AnarchyTags plugin) {
        if (plugin == null || !plugin.isEnabled() || !Bukkit.getPluginManager().isPluginEnabled("voicechat")) {
            return;
        }
        BukkitVoicechatService service = Bukkit.getServicesManager().load(BukkitVoicechatService.class);
        if (service == null) {
            return;
        }
        if (instance == null) {
            instance = new VoiceChatBridge(plugin);
        }
        if (registered.get()) {
            return;
        }
        service.registerPlugin(instance);
        registered.set(true);
        plugin.getLogger().info("Simple Voice Chat API registrada — {voiceicon} nas linhas da tag.");
        instance.ensureServerApi();
    }

    void ensureServerApi() {
        if (serverApi != null) {
            return;
        }
        VoicechatServerApi resolved = VoiceChatServerAccess.tryResolve();
        if (resolved != null) {
            serverApi = resolved;
            VoiceChatServerAccess.logLateBind(plugin, resolved);
            refreshAllVoiceIcons();
        }
    }

    public static void onPlayerJoin(Player player) {
        VoiceChatBridge bridge = instance;
        if (bridge == null || player == null) {
            return;
        }
        bridge.ensureServerApi();
        FoliaTasks.runOnEntityDelayed(bridge.plugin, player, () -> {
            if (player.isOnline()) {
                bridge.refreshPlayerVoiceIcon(player.getUniqueId());
            }
        }, 8L);
        FoliaTasks.runOnEntityDelayed(bridge.plugin, player, () -> {
            if (player.isOnline()) {
                bridge.refreshPlayerVoiceIcon(player.getUniqueId());
            }
        }, 40L);
        FoliaTasks.runOnEntityDelayed(bridge.plugin, player, () -> {
            if (player.isOnline()) {
                bridge.plugin.getNametagManager().refreshViewFor(player);
            }
        }, 40L);
    }

    public static void refreshAllVoiceIcons() {
        VoiceChatBridge bridge = instance;
        if (bridge == null) {
            return;
        }
        bridge.externalPlaceholders.clear();
        for (Player online : Bukkit.getOnlinePlayers()) {
            bridge.refreshPlayerVoiceIcon(online.getUniqueId());
        }
    }

    private void refreshPlayerVoiceIcon(UUID playerId) {
        lastIconKey.remove(playerId);
        externalPlaceholders.remove(playerId);
        notifyIfIconChanged(playerId);
    }

    public static void ensureReady(AnarchyTags plugin) {
        VoiceChatBridge bridge = instance;
        if (bridge != null) {
            bridge.ensureServerApi();
        } else if (plugin != null && Bukkit.getPluginManager().isPluginEnabled("voicechat")) {
            tryRegister(plugin);
        }
    }

    public static boolean isApiReady() {
        VoiceChatBridge bridge = instance;
        return bridge != null && bridge.serverApi != null;
    }

    public static boolean isAddonRegistered() {
        return registered.get();
    }

    /** Jogador com o mod Simple Voice Chat instalado (lado cliente). */
    public static boolean hasClientInstalled(Player player) {
        if (player == null) {
            return false;
        }
        VoiceChatBridge bridge = instance;
        if (bridge != null) {
            bridge.ensureServerApi();
        } else {
            ensureReady(AnarchyTags.getInstance());
            bridge = instance;
        }
        VoicechatServerApi api = bridge != null ? bridge.serverApi : null;
        if (api == null) {
            return false;
        }
        VoicechatConnection connection = api.getConnectionOf(player.getUniqueId());
        return connection != null && connection.isInstalled();
    }

    public static boolean isTalking(UUID playerId) {
        VoiceChatBridge bridge = instance;
        return bridge != null && playerId != null && bridge.isTalkingNow(playerId);
    }

    public static String debugLine(Player target) {
        if (target == null) {
            return "sem jogador";
        }
        AnarchyTags plugin = AnarchyTags.getInstance();
        if (plugin == null) {
            return "plugin desabilitado";
        }
        NametagConfig config = plugin.config().getNametagConfig();
        if (!config.isVoiceChatEnabled()) {
            return "desligado na config";
        }
        String icon = VoiceIconService.iconFor(null, target);
        VoiceIconState state = resolveState(target);
        return "registrado=" + isAddonRegistered()
                + " | api=" + isApiReady()
                + " | eventos=" + (instance != null && instance.voiceEventsRegistered.get())
                + " | falando=" + isTalking(target.getUniqueId())
                + " | estado=" + state
                + " | icone=\"" + icon + "\""
                + " | con=" + connectionDebug(target);
    }

    private static String connectionDebug(Player target) {
        VoiceChatBridge bridge = instance;
        if (bridge == null || bridge.serverApi == null || target == null) {
            return "sem-api";
        }
        VoicechatConnection connection = bridge.serverApi.getConnectionOf(target.getUniqueId());
        if (connection == null) {
            return "null";
        }
        return "inst=" + connection.isInstalled()
                + ",conn=" + connection.isConnected()
                + ",off=" + connection.isDisabled();
    }

    public static VoiceIconState resolveState(Player target) {
        if (target == null) {
            return VoiceIconState.QUIET;
        }
        VoiceChatBridge bridge = instance;
        if (bridge != null) {
            bridge.ensureServerApi();
        } else {
            ensureReady(AnarchyTags.getInstance());
            bridge = instance;
        }
        VoicechatServerApi api = bridge != null ? bridge.serverApi : null;
        if (api == null) {
            return VoiceIconState.NOT_INSTALLED;
        }
        VoicechatConnection connection = api.getConnectionOf(target.getUniqueId());
        if (connection == null || !connection.isInstalled()) {
            return VoiceIconState.NOT_INSTALLED;
        }
        if (!connection.isConnected()) {
            return VoiceIconState.NOT_INSTALLED;
        }
        if (connection.isDisabled()) {
            bridge.clearTalking(target.getUniqueId());
            return VoiceIconState.DISABLED;
        }
        if (bridge.isTalkingNow(target.getUniqueId())) {
            return bridge.whispering.getOrDefault(target.getUniqueId(), false)
                    ? VoiceIconState.WHISPERING
                    : VoiceIconState.TALKING;
        }
        if (connection.isInGroup()) {
            return VoiceIconState.GROUP;
        }
        return VoiceIconState.QUIET;
    }

    public static String groupName(Player target) {
        if (target == null) {
            return "";
        }
        VoiceChatBridge bridge = instance;
        if (bridge != null) {
            bridge.ensureServerApi();
        }
        VoicechatServerApi api = bridge != null ? bridge.serverApi : null;
        if (api == null) {
            return "";
        }
        VoicechatConnection connection = api.getConnectionOf(target.getUniqueId());
        if (connection == null || connection.getGroup() == null) {
            return "";
        }
        String name = connection.getGroup().getName();
        return name == null ? "" : name;
    }

    public static String iconFor(Player viewer, Player target) {
        if (target == null) {
            return "";
        }
        AnarchyTags plugin = AnarchyTags.getInstance();
        if (plugin == null) {
            return "";
        }
        NametagConfig config = plugin.config().getNametagConfig();
        if (!config.isVoiceChatEnabled()) {
            return "";
        }
        if (viewer != null && !hasClientInstalled(viewer)) {
            return "";
        }
        if (config.isVoiceChatUsePlaceholder()) {
            String external = resolveExternalPlaceholder(target, config.getVoiceChatPlaceholder());
            if (external != null) {
                return external;
            }
        }
        return VoiceIconService.iconFor(viewer, target);
    }

    /**
     * Resolve o placeholder externo apenas na região dona e com cache por UUID.
     * Fora da região dona não chama PAPI nem agenda task por pacote: devolve o valor
     * cacheado e, no máximo, uma atualização deduplicada por UUID.
     */
    private static String resolveExternalPlaceholder(Player target, String placeholder) {
        if (target == null || placeholder == null || placeholder.isBlank() || !PlaceholderHelper.isAvailable()) {
            return null;
        }
        VoiceChatBridge bridge = instance;
        if (bridge == null) {
            return null;
        }
        UUID id = target.getUniqueId();
        String key = placeholder.trim();
        long now = System.currentTimeMillis();
        CachedExternalPlaceholder cached = bridge.externalPlaceholders.get(id);
        if (cached != null && cached.matches(key) && cached.expiresAt() > now) {
            return cached.value();
        }

        boolean owned;
        try {
            owned = Bukkit.isOwnedByCurrentRegion(target);
        } catch (RuntimeException e) {
            owned = false;
        }
        if (!owned) {
            bridge.queueExternalPlaceholderRefresh(target, id);
            return cached != null && cached.matches(key) ? cached.value() : null;
        }

        String resolved = PlaceholderHelper.applyTarget(target, key);
        String value = (resolved == null || resolved.equals(key) || resolved.contains("%")) ? null : resolved;
        bridge.externalPlaceholders.put(id, new CachedExternalPlaceholder(key, value, now + EXTERNAL_PLACEHOLDER_TTL_MS));
        return value;
    }

    private void queueExternalPlaceholderRefresh(Player target, UUID id) {
        if (target == null || id == null || !externalRefreshQueued.add(id)) {
            return;
        }
        FoliaTasks.runOnEntity(plugin, target, () -> {
            externalRefreshQueued.remove(id);
            externalPlaceholders.remove(id);
            Nametag nametag = plugin.getNametagManager().get(id);
            if (nametag != null) {
                nametag.forceRefreshAllViewerTexts();
            }
        }, () -> externalRefreshQueued.remove(id));
    }

    public static void clearPlayer(UUID playerId) {
        VoiceChatBridge bridge = instance;
        if (bridge == null || playerId == null) {
            return;
        }
        bridge.clearTalking(playerId);
        bridge.lastIconKey.remove(playerId);
        bridge.externalPlaceholders.remove(playerId);
        bridge.externalRefreshQueued.remove(playerId);
        ScheduledTask task = bridge.talkEndTasks.remove(playerId);
        if (task != null) {
            try {
                task.cancel();
            } catch (RuntimeException ignored) {
                // Scheduler já encerrado.
            }
        }
    }

    private void clearTalking(UUID playerId) {
        talkingUntil.remove(playerId);
        whispering.remove(playerId);
    }

    private boolean voiceTransmitAllowed(UUID playerId) {
        if (serverApi == null) {
            return false;
        }
        VoicechatConnection connection = serverApi.getConnectionOf(playerId);
        return connection != null
                && connection.isInstalled()
                && connection.isConnected()
                && !connection.isDisabled();
    }

    private static boolean hasVoicePayload(byte[] opus) {
        return opus != null && opus.length > 0;
    }

    @Override
    public String getPluginId() {
        return "anarchytags";
    }

    @Override
    public void initialize(VoicechatApi api) {
        plugin.getLogger().info("VoiceChat addon initialize: "
                + (api == null ? "null" : api.getClass().getSimpleName()));
        if (api instanceof VoicechatServerApi server) {
            serverApi = server;
            plugin.getLogger().info("Simple Voice Chat server API ativa.");
            refreshAllVoiceIcons();
        } else {
            ensureServerApi();
        }
    }

    @Override
    public void registerEvents(EventRegistration registration) {
        voiceEventsRegistered.set(true);
        registration.registerEvent(VoicechatServerStartedEvent.class, event -> {
            serverApi = event.getVoicechat();
            plugin.getLogger().info("Simple Voice Chat server iniciado (evento API).");
            refreshAllVoiceIcons();
        });
        registration.registerEvent(MicrophonePacketEvent.class, event -> {
            if (!hasVoicePayload(event.getPacket().getOpusEncodedData())) {
                return;
            }
            onVoiceActivity(event.getSenderConnection(), event.getPacket().isWhispering());
        });
        registration.registerEvent(VoiceDistanceEvent.class, event -> {
            if (!hasVoicePayload(event.getPacket().getOpusEncodedData())) {
                return;
            }
            onVoiceActivity(event.getSenderConnection(), event.getPacket().isWhispering());
        });
        registration.registerEvent(PlayerStateChangedEvent.class, event -> {
            UUID playerId = event.getPlayerUuid();
            if (event.isDisabled() || event.isDisconnected()) {
                clearTalking(playerId);
                externalPlaceholders.remove(playerId);
            }
            notifyIfIconChanged(playerId);
            Player viewer = Bukkit.getPlayer(playerId);
            if (viewer != null) {
                plugin.getNametagManager().refreshViewFor(viewer);
            }
        });
        registration.registerEvent(JoinGroupEvent.class, event -> {
            if (event.getConnection() != null && event.getConnection().getPlayer() != null) {
                notifyIfIconChanged(event.getConnection().getPlayer().getUuid());
            }
        });
        registration.registerEvent(LeaveGroupEvent.class, event -> {
            if (event.getConnection() != null && event.getConnection().getPlayer() != null) {
                notifyIfIconChanged(event.getConnection().getPlayer().getUuid());
            }
        });
    }

    private void onVoiceActivity(VoicechatConnection sender, boolean whisper) {
        if (sender == null || sender.isDisabled() || sender.getPlayer() == null) {
            return;
        }
        onVoiceActivity(sender.getPlayer().getUuid(), whisper);
    }

    private void onVoiceActivity(UUID id, boolean whisper) {
        if (id == null || !voiceTransmitAllowed(id)) {
            return;
        }
        NametagConfig config = plugin.config().getNametagConfig();
        int timeoutMs = config.getVoiceChatTalkTimeoutMs();
        long until = System.currentTimeMillis() + timeoutMs;
        boolean wasTalking = isTalkingNow(id);
        boolean whisperChanged = !Objects.equals(whispering.put(id, whisper), whisper);
        talkingUntil.put(id, until);
        if (!wasTalking || whisperChanged) {
            notifyIfIconChanged(id);
        }
        scheduleTalkEndRefresh(id, timeoutMs);
    }

    private boolean isTalkingNow(UUID id) {
        Long until = talkingUntil.get(id);
        return until != null && until >= System.currentTimeMillis();
    }

    /**
     * Mantém no máximo uma verificação pendente por UUID. Pacotes de voz chegam a cada
     * ~20ms; sem isso, a fila do EntityScheduler cresceria sem limite.
     */
    private void scheduleTalkEndRefresh(UUID playerId, int timeoutMs) {
        Player player = Bukkit.getPlayer(playerId);
        if (player == null || !plugin.isEnabled()) {
            return;
        }
        ScheduledTask existing = talkEndTasks.get(playerId);
        if (existing != null && !existing.isCancelled()) {
            return;
        }
        long ticks = Math.max(2L, timeoutMs / 50L + 1L);
        ScheduledTask task = FoliaTasks.runOnEntityDelayedTask(plugin, player, () -> {
            talkEndTasks.remove(playerId);
            if (!plugin.isEnabled()) {
                return;
            }
            if (isTalkingNow(playerId)) {
                // Ainda falando: reagenda (a task anterior já foi consumida).
                scheduleTalkEndRefresh(playerId, timeoutMs);
            } else {
                notifyIfIconChanged(playerId);
            }
        }, () -> talkEndTasks.remove(playerId), ticks);
        if (task != null) {
            talkEndTasks.put(playerId, task);
        }
    }

    private void notifyIfIconChanged(UUID playerId) {
        if (playerId == null || !plugin.isEnabled()) {
            return;
        }
        Player player = Bukkit.getPlayer(playerId);
        if (player == null) {
            return;
        }
        // resolveState usa apenas a API de voz por UUID (thread-safe).
        String key = resolveState(player).name();
        String previous = lastIconKey.put(playerId, key);
        if (Objects.equals(previous, key)) {
            return;
        }
        Nametag nametag = plugin.getNametagManager().get(playerId);
        if (nametag == null) {
            return;
        }
        FoliaTasks.runOnEntity(plugin, player, nametag::forceRefreshAllViewerTexts);
    }

    private record CachedExternalPlaceholder(String key, String value, long expiresAt) {
        boolean matches(String otherKey) {
            return key.equals(otherKey);
        }
    }
}
