package anarchy.minesky.tags.voice;

import anarchy.minesky.tags.AnarchyTags;
import anarchy.minesky.tags.config.NametagConfig;
import anarchy.minesky.tags.hook.VoiceChatBridge;
import org.bukkit.entity.Player;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Resolve ícone de voz via config (head_url / PAPI) e estado da API Simple Voice Chat.
 */
public final class VoiceIconService {

    private static final Pattern ATVC_ICON = Pattern.compile("(?i)%atvc_(?:icon|_)%");

    private VoiceIconService() {}

    public static String iconFor(Player viewer, Player target) {
        if (target == null) {
            return "";
        }
        NametagConfig config = AnarchyTags.getInstance().config().getNametagConfig();
        if (!config.isVoiceChatEnabled()) {
            return "";
        }
        VoiceIconState state = VoiceChatBridge.resolveState(target);
        return format(config, state);
    }

    public static String format(NametagConfig config, VoiceIconState state) {
        return switch (state) {
            case TALKING -> config.getVoiceChatTalking();
            case WHISPERING -> config.getVoiceChatWhispering();
            case QUIET -> config.getVoiceChatQuiet();
            case GROUP -> config.getVoiceChatGroup();
            case DISABLED -> config.getVoiceChatDisabled();
            case NOT_INSTALLED -> config.getVoiceChatNotInstalled();
        };
    }

    /** Substitui %atvc_icon% / %atvc_% antes do PAPI para respeitar o viewer da nametag. */
    public static String applyAtvcIconPlaceholders(String text, String resolvedIcon) {
        if (text == null || text.isEmpty()) {
            return text == null ? "" : text;
        }
        return ATVC_ICON.matcher(text).replaceAll(Matcher.quoteReplacement(resolvedIcon == null ? "" : resolvedIcon));
    }
}
