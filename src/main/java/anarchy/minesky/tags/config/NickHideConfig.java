package anarchy.minesky.tags.config;

import anarchy.minesky.tags.AnarchyTags;
import anarchy.minesky.tags.hook.LuckPermsHook;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public final class NickHideConfig {

    static final long UNLIMITED_MILLIS = Long.MAX_VALUE / 4;

    private final AnarchyTags plugin;

    private long defaultDurationMillis;
    private long warnRemainingMillis;
    private Map<String, Long> groupDurations = Map.of();
    private volatile boolean spoofSkin = true;
    private volatile boolean tabSortAsDefault = true;
    private volatile boolean hideRankOnObfuscated = true;
    private volatile String bypassPermission = "anarchycore.escondernick.bypass";
    private volatile String usePermission = "anarchytags.nick.ofuscado";

    public NickHideConfig(AnarchyTags plugin) {
        this.plugin = plugin;
    }

    public void load() {
        load(plugin.getConfig());
    }

    public void load(FileConfiguration config) {
        defaultDurationMillis = minutesToMillis(config.getInt("nick-hide.duration-minutes", 20));
        warnRemainingMillis = Math.max(0, config.getInt("nick-hide.warn-remaining-seconds", 90)) * 1000L;
        spoofSkin = config.getBoolean("nick-hide.spoof-skin", true);
        tabSortAsDefault = config.getBoolean("nick-hide.tab-sort-as-default", true);
        hideRankOnObfuscated = config.getBoolean("nick-hide.hide-rank-on-obfuscated", true);
        String bypass = config.getString("nick-hide.bypass-permission", "anarchycore.escondernick.bypass");
        bypassPermission = (bypass == null || bypass.isBlank()) ? "anarchycore.escondernick.bypass" : bypass.trim();
        String use = config.getString("nick-hide.use-permission", "anarchytags.nick.ofuscado");
        usePermission = (use == null || use.isBlank()) ? "anarchytags.nick.ofuscado" : use.trim();

        Map<String, Long> groups = new HashMap<>();
        ConfigurationSection section = config.getConfigurationSection("nick-hide.group-durations");
        if (section != null) {
            for (String key : section.getKeys(false)) {
                if (key == null || key.isBlank()) {
                    continue;
                }
                groups.put(key.toLowerCase(Locale.ROOT), minutesToMillis(section.getInt(key)));
            }
        }
        groupDurations = Map.copyOf(groups);
    }

    public long durationMillisFor(Player player) {
        if (player == null) {
            return defaultDurationMillis;
        }
        Set<String> groups = LuckPermsHook.inheritedGroupNames(player);
        long best = -1L;
        for (String group : groups) {
            Long mapped = groupDurations.get(group);
            if (mapped != null) {
                best = Math.max(best, mapped);
            }
        }
        return best >= 0 ? best : defaultDurationMillis;
    }

    public long getWarnRemainingMillis() {
        return warnRemainingMillis;
    }

    /** Remove a property {@code textures} do GameProfile enviado a quem não tem bypass. */
    public boolean isSpoofSkin() {
        return spoofSkin;
    }

    /**
     * Se true, jogadores com identidade falsa ativa são ordenados no Tab como o grupo
     * {@code default} (peso 0) e pelo {@code fakeName} alfabeticamente.
     */
    public boolean isTabSortAsDefault() {
        return tabSortAsDefault;
    }

    /**
     * Se true, no modo {@code OBFUSCATED} a nametag 3D mostra apenas {@code §k<fakeName>}
     * para viewers sem bypass (sem prefixo/ícone de cargo).
     */
    public boolean isHideRankOnObfuscated() {
        return hideRankOnObfuscated;
    }

    /** Permissão que enxerga a identidade real. */
    public String getBypassPermission() {
        return bypassPermission;
    }

    /** Permissão para usar /escondernick (ofuscar o próprio nick). */
    public String getUsePermission() {
        return usePermission;
    }

    public boolean isUnlimited(long durationMillis) {
        return durationMillis >= UNLIMITED_MILLIS;
    }

    private static long minutesToMillis(int minutes) {
        if (minutes < 0) {
            return UNLIMITED_MILLIS;
        }
        return minutes * 60_000L;
    }
}
