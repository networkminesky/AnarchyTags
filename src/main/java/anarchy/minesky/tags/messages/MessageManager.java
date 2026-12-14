package anarchy.minesky.tags.messages;

import anarchy.minesky.tags.AnarchyTags;
import anarchy.minesky.tags.utils.ComponentUtils;
import net.kyori.adventure.text.Component;
import org.bukkit.command.CommandSender;

import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Carrega e serve as mensagens configuráveis de {@code messages.yml}.
 * <p>
 * Thread-safe e compatível com Folia: mantém apenas snapshots imutáveis (nenhuma leitura de
 * {@link org.bukkit.entity.Player} ou entidade), podendo ser chamado de qualquer região/thread.
 */
public final class MessageManager {

    private static final Pattern HEX_PATTERN = Pattern.compile("&#([A-Fa-f0-9]{6})");
    private static final String DEFAULT_PREFIX = "";

    private final AnarchyTags plugin;
    private final File file;
    private final Object ioLock = new Object();

    /** Conteúdo padrão embutido no JAR (fallback para novas chaves). */
    private final Map<String, String> defaults;
    private final String defaultPrefix;

    private volatile Map<String, String> messages = Map.of();
    private volatile String prefix = DEFAULT_PREFIX;

    public MessageManager(AnarchyTags plugin) {
        this.plugin = plugin;
        this.file = new File(plugin.getDataFolder(), "messages.yml");
        this.defaults = loadDefaults();
        String configuredDefault = defaults.get("prefix");
        this.defaultPrefix = configuredDefault != null ? configuredDefault : DEFAULT_PREFIX;
        this.prefix = defaultPrefix;
        this.messages = Map.copyOf(defaults);
    }

    private Map<String, String> loadDefaults() {
        try (InputStream stream = plugin.getResource("messages.yml")) {
            if (stream == null) {
                return Map.of();
            }
            YamlConfiguration yaml = YamlConfiguration.loadConfiguration(
                    new InputStreamReader(stream, StandardCharsets.UTF_8)
            );
            return flatten(yaml);
        } catch (IOException | RuntimeException e) {
            plugin.getLogger().warning("Falha ao ler messages.yml embutido: " + e.getMessage());
            return Map.of();
        }
    }

    /** Garante que o arquivo padrão exista no disco. */
    public void ensureFile() {
        synchronized (ioLock) {
            if (file.exists()) {
                return;
            }
            try {
                plugin.saveResource("messages.yml", false);
            } catch (IllegalArgumentException e) {
                // Recurso pode não existir; sem problema, os defaults do JAR continuam valendo.
                plugin.getLogger().warning("Recurso messages.yml não encontrado no JAR: " + e.getMessage());
            } catch (RuntimeException e) {
                plugin.getLogger().warning("Falha ao salvar messages.yml padrão: " + e.getMessage());
            }
        }
    }

    /** Recarrega o arquivo do disco aplicando o merge com os defaults. */
    public void reload() {
        String content;
        synchronized (ioLock) {
            if (!file.exists()) {
                ensureFile();
            }
            try {
                content = Files.readString(file.toPath(), StandardCharsets.UTF_8);
            } catch (IOException e) {
                plugin.getLogger().warning("Falha ao ler messages.yml: " + e.getMessage());
                content = null;
            }
        }
        applyContent(content);
    }

    /**
     * Aplica o conteúdo lido (pode ser {@code null}/vazio para usar apenas os defaults).
     * Deve ser chamado na thread global.
     */
    public void applyContent(String content) {
        Map<String, String> merged = new LinkedHashMap<>(defaults);
        if (content != null && !content.isBlank()) {
            try {
                YamlConfiguration yaml = new YamlConfiguration();
                yaml.loadFromString(content);
                merged.putAll(flatten(yaml));
            } catch (Exception e) {
                plugin.getLogger().warning("messages.yml inválido, usando defaults: " + e.getMessage());
            }
        }
        String resolvedPrefix = merged.getOrDefault("prefix", defaultPrefix);
        Map<String, String> snapshot = Map.copyOf(merged);
        this.prefix = resolvedPrefix == null ? DEFAULT_PREFIX : resolvedPrefix;
        this.messages = snapshot;
    }

    private Map<String, String> flatten(YamlConfiguration yaml) {
        Map<String, String> result = new LinkedHashMap<>();
        for (String key : yaml.getKeys(true)) {
            if (yaml.isConfigurationSection(key)) {
                continue;
            }

            String value = yaml.getString(key);
            if (value == null) {
                Object raw = yaml.get(key);
                if (raw != null) {
                    value = String.valueOf(raw);
                }
            }
            if (value != null) {
                result.put(key, value);
            }
        }
        return result;
    }

    /** Mensagem crua (com placeholders substituídos, sem conversão para Component). */
    public String string(String key, Object... placeholders) {
        String template = messages.get(key);
        if (template == null) {
            template = defaults.get(key);
        }
        if (template == null) {
            return "";
        }
        return formatString(template, placeholders);
    }

    /** Mensagem convertida para {@link Component} (legado + MiniMessage + hex). */
    public Component component(String key, Object... placeholders) {
        String text = string(key, placeholders);
        if (text.isBlank()) {
            return null;
        }
        return ComponentUtils.format(convertHex(text));
    }

    /**
     * Envia a mensagem para o destinatário. Mensagens vazias/ausentes não são enviadas.
     */
    public void send(CommandSender sender, String key, Object... placeholders) {
        if (sender == null) {
            return;
        }
        String raw = string(key, placeholders);
        if (raw.isBlank()) {
            return;
        }
        Component component = ComponentUtils.format(convertHex(raw));
        sender.sendMessage(component);
    }

    public boolean hasKey(String key) {
        return messages.containsKey(key) || defaults.containsKey(key);
    }

    public String prefix() {
        return prefix;
    }

    private String formatString(String template, Object... placeholders) {
        String result = template;
        if (result.contains("{prefix}")) {
            result = result.replace("{prefix}", prefix);
        }
        if (placeholders != null && placeholders.length >= 2) {
            for (int i = 0; i + 1 < placeholders.length; i += 2) {
                Object rawKey = placeholders[i];
                if (rawKey == null) {
                    continue;
                }
                String token = "{" + rawKey + "}";
                Object value = placeholders[i + 1];
                result = result.replace(token, value == null ? "" : String.valueOf(value));
            }
        }
        return result;
    }

    /** Converte {@code &#RRGGBB} para o formato legado {@code &x&r&r&g&g&b&b}. */
    private static String convertHex(String input) {
        if (input.indexOf("&#") < 0) {
            return input;
        }
        Matcher matcher = HEX_PATTERN.matcher(input);
        StringBuilder builder = new StringBuilder(input.length() + 16);
        while (matcher.find()) {
            String hex = matcher.group(1);
            StringBuilder replacement = new StringBuilder(14);
            replacement.append('&').append('x');
            for (int i = 0; i < 6; i++) {
                replacement.append('&').append(Character.toLowerCase(hex.charAt(i)));
            }
            matcher.appendReplacement(builder, Matcher.quoteReplacement(replacement.toString()));
        }
        matcher.appendTail(builder);
        return builder.toString();
    }
}
