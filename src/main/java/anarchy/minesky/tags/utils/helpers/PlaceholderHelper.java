package anarchy.minesky.tags.utils.helpers;

import me.clip.placeholderapi.PlaceholderAPI;
import me.clip.placeholderapi.PlaceholderAPIPlugin;
import me.clip.placeholderapi.expansion.PlaceholderExpansion;
import me.clip.placeholderapi.expansion.Relational;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Resolução de placeholders com cache de expansões relacionais.
 *
 * <p>Regras importantes:</p>
 * <ul>
 *     <li>{@code %rel_...%} só é chamado se a string realmente tiver placeholders
 *     relacionais — assim o {@code Player} do viewer não é tocado sem necessidade.</li>
 *     <li>{@code isRegistered}/{@code getExpansion} ficam em cache por identificador.
 *     Use {@link #invalidateCache()} em {@code PluginEnableEvent}.</li>
 * </ul>
 */
public final class PlaceholderHelper {

    private static final Pattern PLACEHOLDER = Pattern.compile("%([^%]+)%");
    private static final int MAX_SYNTAX_CACHE = 512;

    /** identificador -> a expansão implementa {@link Relational}? */
    private static final Map<String, Boolean> RELATIONAL_BY_IDENTIFIER = new ConcurrentHashMap<>();
    /** texto original -> texto com sintaxe %rel_...% */
    private static final Map<String, String> RELATIONAL_SYNTAX_CACHE = new ConcurrentHashMap<>();

    private PlaceholderHelper() {}

    public static boolean isAvailable() {
        return Bukkit.getPluginManager().isPluginEnabled("PlaceholderAPI");
    }

    /** Expansões e sintaxe podem mudar quando um plugin é habilitado. */
    public static void invalidateCache() {
        RELATIONAL_BY_IDENTIFIER.clear();
        RELATIONAL_SYNTAX_CACHE.clear();
    }

    public static String applyTarget(Player target, String text) {
        if (text == null || text.isBlank() || !isAvailable()) {
            return text == null ? "" : text;
        }
        return PlaceholderAPI.setPlaceholders(target, text);
    }

    /**
     * Aplica placeholders com suporte a expansões {@link Relational} do Anarchy
     * ({@code %rel_<id>_<params>%} no PAPI 2.12+). Aceita também
     * {@code %anarchyeconomy_formatted_tab%} na config e converte automaticamente.
     */
    public static String apply(Player viewer, Player target, String text) {
        if (text == null || text.isBlank() || !isAvailable()) {
            return text == null ? "" : text;
        }
        if (target == null) {
            return text;
        }

        String relational = toRelationalSyntax(text);
        // Evita setRelationalPlaceholders (e tocar no Player do viewer) quando não há %rel_...%
        if (viewer != null && containsRelational(relational)) {
            relational = PlaceholderAPI.setRelationalPlaceholders(viewer, target, relational);
        }
        return PlaceholderAPI.setPlaceholders(target, relational);
    }

    /** True se, após a conversão automática, o texto contém placeholders relacionais. */
    public static boolean usesRelationalPlaceholders(String text) {
        if (text == null || text.isBlank() || !isAvailable()) {
            return false;
        }
        return containsRelational(toRelationalSyntax(text));
    }

    static String toRelationalSyntax(String text) {
        if (text == null || text.isEmpty()) {
            return text == null ? "" : text;
        }
        String cached = RELATIONAL_SYNTAX_CACHE.get(text);
        if (cached != null) {
            return cached;
        }
        String converted = convertRelationalSyntax(text);
        cacheSyntax(text, converted);
        return converted;
    }

    private static String convertRelationalSyntax(String text) {
        Matcher matcher = PLACEHOLDER.matcher(text);
        StringBuffer buffer = new StringBuffer(text.length());
        while (matcher.find()) {
            String inner = matcher.group(1);
            if (inner.regionMatches(true, 0, "rel_", 0, 4)) {
                matcher.appendReplacement(buffer, Matcher.quoteReplacement(matcher.group(0)));
                continue;
            }

            int separator = inner.indexOf('_');
            if (separator <= 0) {
                matcher.appendReplacement(buffer, Matcher.quoteReplacement(matcher.group(0)));
                continue;
            }

            String identifier = inner.substring(0, separator).toLowerCase();
            if (!isRelationalIdentifier(identifier)) {
                matcher.appendReplacement(buffer, Matcher.quoteReplacement(matcher.group(0)));
                continue;
            }

            matcher.appendReplacement(buffer, Matcher.quoteReplacement("%rel_" + inner + "%"));
        }
        matcher.appendTail(buffer);
        return buffer.toString();
    }

    private static boolean isRelationalIdentifier(String identifier) {
        return RELATIONAL_BY_IDENTIFIER.computeIfAbsent(identifier, id -> {
            if (!PlaceholderAPI.isRegistered(id)) {
                return false;
            }
            PlaceholderAPIPlugin api = PlaceholderAPIPlugin.getInstance();
            if (api == null) {
                return false;
            }
            PlaceholderExpansion expansion = api.getLocalExpansionManager().getExpansion(id);
            return expansion instanceof Relational;
        });
    }

    private static boolean containsRelational(String text) {
        if (text == null || text.isEmpty()) {
            return false;
        }
        Matcher matcher = PLACEHOLDER.matcher(text);
        while (matcher.find()) {
            if (matcher.group(1).regionMatches(true, 0, "rel_", 0, 4)) {
                return true;
            }
        }
        return false;
    }

    private static void cacheSyntax(String original, String converted) {
        if (RELATIONAL_SYNTAX_CACHE.size() >= MAX_SYNTAX_CACHE) {
            Iterator<String> iterator = RELATIONAL_SYNTAX_CACHE.keySet().iterator();
            if (iterator.hasNext()) {
                iterator.next();
                iterator.remove();
            }
        }
        RELATIONAL_SYNTAX_CACHE.put(original, converted);
    }
}
