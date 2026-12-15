package anarchy.minesky.tags;

import anarchy.minesky.tags.api.AnarchyTagsAPI;
import anarchy.minesky.tags.command.AnarchyTagsCommand;
import anarchy.minesky.tags.command.EsconderNickCommand;
import anarchy.minesky.tags.config.AnarchyTagsConfig;
import anarchy.minesky.tags.hook.TagPlaceholder;
import anarchy.minesky.tags.hook.TagsPlayerConfig;
import anarchy.minesky.tags.hook.VoiceChatBridge;
import anarchy.minesky.tags.hook.VoicePlaceholderHook;
import anarchy.minesky.tags.listener.PlayerListener;
import anarchy.minesky.tags.listener.VanishListener;
import anarchy.minesky.tags.messages.MessageManager;
import anarchy.minesky.tags.nick.NickHideChatListener;
import anarchy.minesky.tags.nick.NickHideManager;
import anarchy.minesky.tags.nick.NickHidePacketListener;
import anarchy.minesky.tags.nametags.NametagManager;
import anarchy.minesky.tags.nametags.NametagScheduler;
import anarchy.minesky.tags.nametags.PassengerMountListener;
import anarchy.minesky.tags.nametags.PlayerConfigPreferenceWatcher;
import anarchy.minesky.tags.scoreboard.ScoreboardManager;
import anarchy.minesky.tags.scoreboard.ScoreboardUpdateTask;
import anarchy.minesky.tags.sorting.LuckPermsSortListener;
import anarchy.minesky.tags.sorting.TabOrder;
import anarchy.minesky.tags.util.FoliaTasks;
import anarchy.minesky.tags.utils.ComponentUtils;
import anarchy.minesky.tags.utils.helpers.DependencyHelper;
import anarchy.minesky.tags.utils.helpers.PlaceholderHelper;

import com.github.retrooper.packetevents.PacketEvents;
import org.bukkit.Bukkit;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.server.PluginEnableEvent;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.logging.Level;

public final class AnarchyTags extends JavaPlugin {

    private static AnarchyTags instance;

    private AnarchyTagsConfig config;
    private MessageManager messageManager;
    private TabOrder tabOrder;
    private NametagManager nametagManager;
    private NametagScheduler nametagScheduler;
    private PlayerConfigPreferenceWatcher preferenceWatcher;
    private ScoreboardManager scoreboardManager;
    private ScoreboardUpdateTask scoreboardUpdateTask;
    private NickHideManager nickHideManager;
    private PassengerMountListener passengerMountListener;
    private TagPlaceholder tagPlaceholder;
    private LuckPermsSortListener luckPermsSortListener;
    private NickHidePacketListener nickHidePacketListener;

    @Override
    public void onEnable() {
        instance = this;
        saveDefaultConfig();

        messageManager = new MessageManager(this);
        messageManager.ensureFile();
        messageManager.reload();

        config = new AnarchyTagsConfig(this);
        config.load();

        tabOrder = new TabOrder(this);
        nametagManager = new NametagManager(tabOrder);
        luckPermsSortListener = new LuckPermsSortListener(this);
        nametagScheduler = new NametagScheduler(this);
        preferenceWatcher = new PlayerConfigPreferenceWatcher(this, nametagManager);
        scoreboardManager = new ScoreboardManager(this);
        scoreboardUpdateTask = new ScoreboardUpdateTask(this, scoreboardManager);
        nickHideManager = new NickHideManager(this);
        nickHideManager.start();
        passengerMountListener = new PassengerMountListener(nametagManager);
        PacketEvents.getAPI().getEventManager().registerListener(passengerMountListener);
        nickHidePacketListener = new NickHidePacketListener(this);
        PacketEvents.getAPI().getEventManager().registerListener(nickHidePacketListener);
        getServer().getPluginManager().registerEvents(new NickHideChatListener(this), this);
        registerTagPlaceholder();
        VoicePlaceholderHook.register();
        nametagScheduler.start();
        preferenceWatcher.start();
        scoreboardUpdateTask.start();
        tabOrder.start();
        luckPermsSortListener.register();

        getServer().getServicesManager().register(
                AnarchyTagsAPI.class,
                nametagManager,
                this,
                ServicePriority.Normal
        );

        getServer().getPluginManager().registerEvents(new PlayerListener(this), this);
        getServer().getPluginManager().registerEvents(new VanishListener(this), this);

        TagsPlayerConfig.register(this, config.getNametagConfig(), config.getScoreboardConfig());

        AnarchyTagsCommand command = new AnarchyTagsCommand(this);
        if (getCommand("anarchytags") != null) {
            getCommand("anarchytags").setExecutor(command);
            getCommand("anarchytags").setTabCompleter(command);
        }

        EsconderNickCommand esconderNick = new EsconderNickCommand(this);
        if (getCommand("escondernick") != null) {
            getCommand("escondernick").setExecutor(esconderNick);
            getCommand("escondernick").setTabCompleter(esconderNick);
        }

        DependencyHelper.load();
        VoiceChatBridge.scheduleRegister(this);

        getServer().getPluginManager().registerEvents(new Listener() {
            @EventHandler
            public void onPluginEnable(PluginEnableEvent event) {
                // Expansões/cabeças podem ter ficado disponíveis agora.
                PlaceholderHelper.invalidateCache();
                ComponentUtils.invalidateCache();
                String name = event.getPlugin().getName();
                if ("PlaceholderAPI".equals(name)) {
                    registerTagPlaceholder();
                    VoicePlaceholderHook.register();
                }
                if ("voicechat".equalsIgnoreCase(name) || "VoiceChatPlaceholders".equalsIgnoreCase(name)) {
                    VoiceChatBridge.tryRegister(AnarchyTags.this);
                }
                if ("PlaceholderAPI".equals(name)
                        || "AnarchyEconomy".equals(name)
                        || "AnarchyClans".equals(name)
                        || "LuckPerms".equals(name)) {
                    if ("LuckPerms".equals(name)) {
                        luckPermsSortListener.register();
                    }
                    for (var nametag : nametagManager.getAll()) {
                        FoliaTasks.runOnEntity(
                                AnarchyTags.this,
                                nametag.getPlayer(),
                                nametag::refreshAllViewerTextsIfChanged
                        );
                    }
                    tabOrder.recomputeChangedAsync();
                    scoreboardManager.refreshAll();
                }
            }
        }, this);

        // Jogadores já online (plugin load/reload) precisam de tags/tab/scoreboard de novo.
        bootstrapOnlinePlayers();

        getLogger().info("AnarchyTags v" + getPluginMeta().getVersion() + " (DisplayTags-style / Folia 26.3) ativado.");
    }

    /**
     * No Folia, {@code PlayerClientLoadedWorldEvent} não dispara para quem já estava online
     * durante um load/reload do plugin. Aqui refazemos o init nas regiões donas.
     */
    private void bootstrapOnlinePlayers() {
        for (Player player : Bukkit.getOnlinePlayers()) {
            // UNKNOWN permissivo só vale para pares entre quem já estava online agora;
            // quem entrar por join normal começa UNTRACKED até o TrackEntityEvent.
            nametagManager.markBootstrap(player);
            if (config.getNametagConfig().isEnabled()) {
                nametagManager.scheduleJoin(player);
            }
            FoliaTasks.runOnEntityDelayed(this, player, () -> {
                if (!isEnabled() || !player.isOnline()) {
                    return;
                }
                if (config.getNametagConfig().isEnabled()) {
                    preferenceWatcher.seed(player);
                }
                if (config.getScoreboardConfig().isEnabled()) {
                    scoreboardUpdateTask.seed(player);
                }
            }, 20L);
        }
    }

    private void registerTagPlaceholder() {
        if (!getServer().getPluginManager().isPluginEnabled("PlaceholderAPI")) {
            return;
        }
        if (tagPlaceholder == null) {
            tagPlaceholder = new TagPlaceholder(this);
        }
        if (!tagPlaceholder.isRegistered()) {
        	boolean ok = tagPlaceholder.register();
         	getLogger().info("TagPlaceholder (%anarchytags_playtime%) register() = " + ok);
        }
    }

    @Override
    public void onDisable() {
        if (luckPermsSortListener != null) {
            luckPermsSortListener.unregister();
        }
        if (tabOrder != null) {
            tabOrder.stop();
        }
        if (nametagScheduler != null) {
            nametagScheduler.stop();
        }
        if (preferenceWatcher != null) {
            preferenceWatcher.stop();
        }
        if (scoreboardUpdateTask != null) {
            scoreboardUpdateTask.stop();
        }
        if (nickHideManager != null) {
            nickHideManager.stop();
        }
        if (scoreboardManager != null) {
            // Somente pacotes (PacketEvents); não toca em mundo/inventário/localização.
            scoreboardManager.unloadAll();
        }
        if (nametagManager != null) {
            nametagManager.removeAll();
        }
        if (passengerMountListener != null) {
            PacketEvents.getAPI().getEventManager().unregisterListener(passengerMountListener);
            passengerMountListener = null;
        }
        if (nickHidePacketListener != null) {
            PacketEvents.getAPI().getEventManager().unregisterListener(nickHidePacketListener);
            nickHidePacketListener = null;
        }
        VoiceChatBridge.shutdown();
        VoicePlaceholderHook.unregister();
        if (tagPlaceholder != null) {
            if (tagPlaceholder.isRegistered()) {
                tagPlaceholder.unregister();
            }
            tagPlaceholder = null;
        }
        getServer().getServicesManager().unregisterAll(this);
        instance = null;
        getLogger().info("AnarchyTags desabilitado.");
    }

    /**
     * Reload em duas fases: leitura do YAML no AsyncScheduler e aplicação dos valores na
     * thread global. {@code plugin.reloadConfig()} nunca é chamado fora da thread global.
     *
     * @return true se a recarga foi agendada.
     */
    public boolean reloadPlugin() {
        if (!isEnabled()) {
            return false;
        }
        File file = new File(getDataFolder(), "config.yml");
        File messagesFile = new File(getDataFolder(), "messages.yml");
        try {
            FoliaTasks.runAsync(this, () -> {
                YamlConfiguration loaded;
                try {
                    loaded = YamlConfiguration.loadConfiguration(file);
                } catch (RuntimeException e) {
                    getLogger().log(Level.SEVERE, "Falha ao ler config.yml: " + e.getMessage(), e);
                    return;
                }
                String messagesContent;
                try {
                    messagesContent = messagesFile.exists()
                            ? Files.readString(messagesFile.toPath(), StandardCharsets.UTF_8)
                            : null;
                } catch (IOException e) {
                    getLogger().log(Level.SEVERE, "Falha ao ler messages.yml: " + e.getMessage(), e);
                    messagesContent = null;
                }
                String finalMessagesContent = messagesContent;
                try {
                    Bukkit.getGlobalRegionScheduler().execute(this, () -> applyReload(loaded, finalMessagesContent));
                } catch (RuntimeException e) {
                    getLogger().log(Level.SEVERE, "Falha ao agendar aplicação do reload: " + e.getMessage(), e);
                }
            });
            return true;
        } catch (RuntimeException e) {
            getLogger().log(Level.SEVERE, "Falha ao iniciar reload: " + e.getMessage(), e);
            return false;
        }
    }

    private void applyReload(YamlConfiguration loaded, String messagesContent) {
        if (!isEnabled()) {
            return;
        }
        try {
            if (messageManager != null) {
                messageManager.applyContent(messagesContent);
            }
            config.apply(loaded);
            nickHideManager.reload();
            TagsPlayerConfig.register(this, config.getNametagConfig(), config.getScoreboardConfig());

            nametagScheduler.stop();
            preferenceWatcher.stop();
            scoreboardUpdateTask.stop();

            if (config.getNametagConfig().isSortingEnabled()) {
                tabOrder.start();
            } else {
                tabOrder.stop();
            }
            luckPermsSortListener.register();

            if (config.getNametagConfig().isEnabled()) {
                nametagManager.reloadOnline();
                nametagScheduler.start();
                preferenceWatcher.start();
            } else {
                nametagManager.removeAll();
            }

            scoreboardUpdateTask.start();
            if (config.getScoreboardConfig().isEnabled()) {
                scoreboardManager.refreshAll();
            } else {
                scoreboardManager.unloadAll();
            }
            VoiceChatBridge.refreshAllVoiceIcons();
        } catch (Exception e) {
            getLogger().log(Level.SEVERE, "Falha ao recarregar AnarchyTags: " + e.getMessage(), e);
        }
    }

    public static AnarchyTags getInstance() {
        return instance;
    }

    public static AnarchyTagsAPI getAPI() {
        return instance != null ? instance.nametagManager : null;
    }

    public AnarchyTagsConfig config() {
        return config;
    }

    public MessageManager getMessageManager() {
        return messageManager;
    }

    public NametagManager getNametagManager() {
        return nametagManager;
    }

    public PlayerConfigPreferenceWatcher getPreferenceWatcher() {
        return preferenceWatcher;
    }

    public ScoreboardManager getScoreboardManager() {
        return scoreboardManager;
    }

    public ScoreboardUpdateTask getScoreboardUpdateTask() {
        return scoreboardUpdateTask;
    }

    public NickHideManager getNickHideManager() {
        return nickHideManager;
    }

    public NickHidePacketListener getNickHidePacketListener() {
        return nickHidePacketListener;
    }
}
