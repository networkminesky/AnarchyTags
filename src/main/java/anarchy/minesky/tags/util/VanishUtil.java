package anarchy.minesky.tags.util;

import org.bukkit.entity.Player;
import org.bukkit.metadata.MetadataValue;

import java.lang.reflect.Method;

public final class VanishUtil {

    private static final long RETRY_INTERVAL_MS = 10_000L;

    private static volatile Method vanishMethod;
    private static volatile boolean resolved;
    private static volatile long lastAttemptMs;

    private VanishUtil() {}

    public static boolean isVanished(Player player) {
        if (player == null || !player.isOnline()) {
            return false;
        }

        if (player.hasMetadata("vanished")) {
            for (MetadataValue meta : player.getMetadata("vanished")) {
                if (meta.asBoolean()) {
                    return true;
                }
            }
        }

        if (player.hasMetadata("vanish")) {
            for (MetadataValue meta : player.getMetadata("vanish")) {
                if (meta.asBoolean()) {
                    return true;
                }
            }
        }

        Method method = vanishMethod();
        if (method == null) {
            return false;
        }
        try {
            return (boolean) method.invoke(null, player);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Força nova tentativa de resolver a API de vanish (ex.: plugin carregado depois). */
    public static void invalidate() {
        resolved = false;
        vanishMethod = null;
    }

    private static Method vanishMethod() {
        Method cached = vanishMethod;
        if (cached != null) {
            return cached;
        }
        long now = System.currentTimeMillis();
        if (resolved && now - lastAttemptMs < RETRY_INTERVAL_MS) {
            return null;
        }
        synchronized (VanishUtil.class) {
            if (vanishMethod != null) {
                return vanishMethod;
            }
            now = System.currentTimeMillis();
            if (resolved && now - lastAttemptMs < RETRY_INTERVAL_MS) {
                return null;
            }
            lastAttemptMs = now;
            resolved = true;
            try {
                Class<?> apiClass = Class.forName("anarchy.minesky.api.vanish.VanishAPI");
                vanishMethod = apiClass.getMethod("isInvisible", Player.class);
            } catch (Throwable ignored) {
                vanishMethod = null;
            }
            return vanishMethod;
        }
    }
}
