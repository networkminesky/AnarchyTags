package anarchy.minesky.tags.utils;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextColor;

/**
 * Paleta e composição de mensagens de chat no estilo Vanilla Clean + DonutSMP.
 */
public final class TagChatTheme {

    public static final String POSITIVE = "#4ADE80";
    public static final String WARNING = "#FBBF24";
    public static final String DANGER = "#F87171";
    public static final String ACCENT = "#38BDF8";
    public static final String MUTED = "#9CA3AF";
    public static final String DIVIDER = "#4B5563";
    public static final String TEXT = "#FFFFFF";

    private TagChatTheme() {}

    public static TextColor color(String hex) {
        return TextColor.fromHexString(hex);
    }

  /** {@code &#RRGGBB} via serializador legado do plugin. */
    public static Component legacy(String input) {
        return ComponentUtils.format(input);
    }

    public static Component divider() {
        return Component.text(" • ", color(DIVIDER));
    }

    /** {@code Título} + divider + detalhe único em muted. */
    public static Component line(String title, String titleHex, String detail) {
        return Component.text(title, color(titleHex))
                .append(divider())
                .append(Component.text(detail, color(MUTED)));
    }

    /** {@code Título} + divider + muted + valor (TEXT) + muted. */
    public static Component lineWithValue(String title, String titleHex, String before, String value, String after) {
        return Component.text(title, color(titleHex))
                .append(divider())
                .append(Component.text(before, color(MUTED)))
                .append(Component.text(value, color(TEXT)))
                .append(Component.text(after, color(MUTED)));
    }

    /** Linha de debug/admin: rótulo muted + valor branco. */
    public static Component debugLine(String label, String value) {
        return Component.text(label + ": ", color(MUTED))
                .append(Component.text(value, color(TEXT)));
    }

    /** Cabeçalho de seção (debug/admin). */
    public static Component section(String title) {
        return Component.text(title, color(ACCENT));
    }

    public static Component positive(String title, String detail) {
        return line(title, POSITIVE, detail);
    }

    public static Component warning(String title, String detail) {
        return line(title, WARNING, detail);
    }

    public static Component danger(String title, String detail) {
        return line(title, DANGER, detail);
    }

    public static Component accent(String title, String detail) {
        return line(title, ACCENT, detail);
    }

    public static Component warningWithTime(String before, String time, String after) {
        return lineWithValue("Atenção", WARNING, before, time, after);
    }
}