package dev.lackluster.redmagichelper.config;

import android.content.SharedPreferences;

/**
 * A deliberately small, process-safe view of the module configuration.
 *
 * The LSPosed side reads the remote preference file exposed by LibXposed. The
 * settings activity writes the same keys to its local preference file; the
 * original module uses this same remote/local fallback pattern.
 */
public final class ModuleConfig {
    private final SharedPreferences preferences;
    private final java.util.Map<String, Object> providerValues = new java.util.concurrent.ConcurrentHashMap<>();

    public ModuleConfig(SharedPreferences preferences) {
        this.preferences = preferences;
    }

    public boolean hasRemotePreferences() {
        return preferences != null;
    }

    public boolean updateFromProvider(android.os.Bundle bundle) {
        if (bundle == null) return false;
        boolean changed = false;
        java.util.Map<String, Object> nextValues = new java.util.HashMap<>();
        for (String key : bundle.keySet()) {
            Object v = bundle.get(key);
            if (v != null) {
                nextValues.put(key, v);
                Object previous = currentRawValue(key);
                if (!valuesEquivalent(previous, v)) {
                    changed = true;
                }
            }
        }
        if (!changed) {
            if (!providerValues.isEmpty()) {
                for (String oldKey : providerValues.keySet()) {
                    if (!nextValues.containsKey(oldKey)) {
                        changed = true;
                        break;
                    }
                }
            } else if (preferences != null) {
                try {
                    for (String oldKey : preferences.getAll().keySet()) {
                        if (!nextValues.containsKey(oldKey)) {
                            changed = true;
                            break;
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        providerValues.clear();
        providerValues.putAll(nextValues);
        return changed;
    }

    private static boolean valuesEquivalent(Object left, Object right) {
        if (java.util.Objects.equals(left, right)) {
            return true;
        }
        if (left instanceof java.util.Collection<?> && right instanceof java.util.Collection<?>) {
            java.util.Collection<?> a = (java.util.Collection<?>) left;
            java.util.Collection<?> b = (java.util.Collection<?>) right;
            return a.size() == b.size() && a.containsAll(b);
        }
        return false;
    }

    private Object currentRawValue(String key) {
        if (providerValues.containsKey(key)) {
            return providerValues.get(key);
        }
        if (preferences == null) {
            return null;
        }
        try {
            return preferences.getAll().get(key);
        } catch (Throwable ignored) {
            return null;
        }
    }

    public boolean enabled() {
        return getBoolean("enable_module", true);
    }

    public boolean neostoreSkipSplash() {
        return getBoolean("neostore_skip_splash", false);
    }

    public boolean neogamecenterSkipSplash() {
        return getBoolean("neogamecenter_skip_splash", false);
    }

    public boolean neostoreAutoSign() {
        return getBoolean("neostore_auto_sign", false);
    }

    public boolean neostoreHideMineRecommend() {
        return getBoolean("neostore_hide_mine_recommend", false);
    }

    public boolean neostoreHideSearchHint() {
        return getBoolean("neostore_hide_search_hint", false);
    }

    public boolean neostoreHideSearchDiscover() {
        return getBoolean("neostore_hide_search_discover", false);
    }

    public boolean neogameLocalSvip() {
        return getBoolean("neogame_local_svip", false);
    }

    public boolean gameSuperResolutionUnlimitedApps() {
        return getBoolean("game_super_resolution_unlimited_apps", false);
    }

    public boolean gameAudioEqualizerAllGames() {
        return getBoolean("game_audio_equalizer_all_games", false);
    }

    public boolean desktopRecentTaskDisplayMemory() {
        return getBoolean("system_desktop_recent_task_display_memory", false);
    }

    public boolean beautifySkipSplashAds() {
        return getBoolean("beautify_skip_splash_ads", false);
    }

    public boolean systemuiUseNativeNotificationIcon() {
        return getBoolean("systemui_native_notification_icon", true);
    }

    public boolean systemuiUseShadeNativeNotificationIcon() {
        return getBoolean("systemui_shade_native_notification_icon", false);
    }

    public boolean systemuiMaterialMediaPlayer() {
        return getBoolean("systemui_material_media_player", false);
    }

    public boolean getBoolean(String key, boolean defaultValue) {
        if (providerValues.containsKey(key)) {
            Object val = providerValues.get(key);
            if (val instanceof Boolean) {
                return (Boolean) val;
            }
            if (val instanceof String) {
                return Boolean.parseBoolean((String) val);
            }
        }
        if (preferences == null) {
            return defaultValue;
        }
        try {
            return preferences.getBoolean(key, defaultValue);
        } catch (Throwable ignored) {
            return defaultValue;
        }
    }

    public int getInt(String key, int defaultValue) {
        if (providerValues.containsKey(key)) {
            Object val = providerValues.get(key);
            if (val instanceof Number) {
                return ((Number) val).intValue();
            }
            if (val instanceof String) {
                try {
                    return Integer.parseInt((String) val);
                } catch (Throwable ignored) {}
            }
        }
        if (preferences == null) {
            return defaultValue;
        }
        try {
            return preferences.getInt(key, defaultValue);
        } catch (Throwable ignored) {
            // EditTextPreference and older module versions may persist the
            // same numeric setting as a String. Keep the hook side tolerant
            // without changing the stored value.
            try {
                Object value = preferences.getAll().get(key);
                if (value instanceof Number) {
                    return ((Number) value).intValue();
                }
                if (value instanceof String) {
                    return Integer.parseInt((String) value);
                }
            } catch (Throwable ignoredAgain) {
                // Fall through to the caller's safe default.
            }
            return defaultValue;
        }
    }

    public int getIntFlexible(String key, int defaultValue) {
        return getInt(key, defaultValue);
    }

    public float getFloat(String key, float defaultValue) {
        if (providerValues.containsKey(key)) {
            Object val = providerValues.get(key);
            if (val instanceof Number) {
                return ((Number) val).floatValue();
            }
            if (val instanceof String) {
                try {
                    return Float.parseFloat((String) val);
                } catch (Throwable ignored) {}
            }
        }
        if (preferences == null) {
            return defaultValue;
        }
        try {
            return preferences.getFloat(key, defaultValue);
        } catch (Throwable ignored) {
            try {
                Object value = preferences.getAll().get(key);
                if (value instanceof Number) {
                    return ((Number) value).floatValue();
                }
                if (value instanceof String) {
                    return Float.parseFloat((String) value);
                }
            } catch (Throwable ignoredAgain) {
            }
            return defaultValue;
        }
    }

    public long getLong(String key, long defaultValue) {
        if (providerValues.containsKey(key)) {
            Object val = providerValues.get(key);
            if (val instanceof Number) {
                return ((Number) val).longValue();
            }
            if (val instanceof String) {
                try {
                    return Long.parseLong((String) val);
                } catch (Throwable ignored) {}
            }
        }
        if (preferences == null) {
            return defaultValue;
        }
        try {
            return preferences.getLong(key, defaultValue);
        } catch (Throwable ignored) {
            return defaultValue;
        }
    }

    public String getString(String key, String defaultValue) {
        if (providerValues.containsKey(key)) {
            Object val = providerValues.get(key);
            if (val != null) {
                return String.valueOf(val);
            }
        }
        if (preferences == null) {
            return defaultValue;
        }
        try {
            return preferences.getString(key, defaultValue);
        } catch (Throwable ignored) {
            return defaultValue;
        }
    }
}
