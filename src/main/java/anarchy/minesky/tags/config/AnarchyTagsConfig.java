package anarchy.minesky.tags.config;

import anarchy.minesky.tags.AnarchyTags;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.io.IOException;

public class AnarchyTagsConfig {

    private final AnarchyTags plugin;
    private final NametagConfig nametagConfig;
    private final ScoreboardConfig scoreboardConfig;
    private final NickHideConfig nickHideConfig;

    public AnarchyTagsConfig(AnarchyTags plugin) {
        this.plugin = plugin;
        this.nametagConfig = new NametagConfig(plugin);
        this.scoreboardConfig = new ScoreboardConfig(plugin);
        this.nickHideConfig = new NickHideConfig(plugin);
    }

    public void load() {
        nametagConfig.load();
        scoreboardConfig.load();
        nickHideConfig.load();
    }

    public void reload() throws IOException, InvalidConfigurationException {
        File file = new File(plugin.getDataFolder(), "config.yml");
        YamlConfiguration config = new YamlConfiguration();
        config.load(file);
        apply(config);
    }

    /**
     * Aplica valores já carregados — deve ser chamado na thread global
     * (nunca direto do AsyncScheduler).
     */
    public void apply(FileConfiguration config) {
        nametagConfig.load(config);
        scoreboardConfig.load(config);
        nickHideConfig.load(config);
    }

    public NametagConfig getNametagConfig() {
        return nametagConfig;
    }

    public ScoreboardConfig getScoreboardConfig() {
        return scoreboardConfig;
    }

    public NickHideConfig getNickHideConfig() {
        return nickHideConfig;
    }
}
