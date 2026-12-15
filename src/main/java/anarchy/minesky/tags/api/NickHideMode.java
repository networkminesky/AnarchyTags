package anarchy.minesky.tags.api;

/**
 * Modo público de exibição do nick/tag de um jogador.
 *
 * <p>É o mapeamento estável dos estados internos do {@code /escondernick}:</p>
 * <ul>
 *     <li>{@link #NORMAL} — nick visível, linha do nick habilitada;</li>
 *     <li>{@link #NO_NICKLINE} — linha do nick desabilitada (prefixo/clã/economia continuam);</li>
 *     <li>{@link #OBFUSCATED} — nick ofuscado ({@code /escondernick}), identidade falsa ativa;</li>
 *     <li>{@link #INVISIBLE} — nametag totalmente oculta ({@code /escondernick invisivel}).</li>
 * </ul>
 */
public enum NickHideMode {

    NORMAL,
    NO_NICKLINE,
    OBFUSCATED,
    INVISIBLE;

    /**
     * Converte o modo interno do plugin para o modo público.
     *
     * @param internal        modo interno persistido
     * @param nickLineEnabled se a linha do nick está habilitada (relevante só para {@code OFF})
     */
    public static NickHideMode fromInternal(anarchy.minesky.tags.nick.NickHideMode internal,
                                            boolean nickLineEnabled) {
        if (internal == null) {
            return nickLineEnabled ? NORMAL : NO_NICKLINE;
        }
        return switch (internal) {
            case OBFUSCATED -> OBFUSCATED;
            case FULL_HIDDEN -> INVISIBLE;
            case OFF -> nickLineEnabled ? NORMAL : NO_NICKLINE;
        };
    }

    /** {@code true} quando existe identidade falsa ativa (nick ofuscado). */
    public boolean isNickHidden() {
        return this == OBFUSCATED;
    }

    /** {@code true} quando a nametag 3D está totalmente oculta. */
    public boolean isTagInvisible() {
        return this == INVISIBLE;
    }
}
