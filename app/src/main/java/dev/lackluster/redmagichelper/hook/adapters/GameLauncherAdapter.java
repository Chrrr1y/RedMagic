package dev.lackluster.redmagichelper.hook.adapters;

import android.content.ContentResolver;
import android.content.Context;
import android.os.Binder;
import android.os.Handler;
import android.os.Message;
import android.provider.Settings;
import java.lang.reflect.Method;

import dev.lackluster.redmagichelper.hook.HostAdapter;
import dev.lackluster.redmagichelper.hook.HookSession;

/** Game-space hooks reconstructed from the offline dispatcher and host APKs. */
public final class GameLauncherAdapter implements HostAdapter {
    private static volatile String lastKnownLinePackage = null;

    @Override
    public void install(HookSession session) {
        // Always guard ApplicationPackageManagerMifavor against user-999 -> user-0 fallback
        // when called from user 0 (cn.nubia.gamelauncher), otherwise CardHelper.hasCloneApp()
        // falsely detects every uncloned game as dual-app whenever Settings.Global.doubleapp_package_name
        // contains cn.nubia.gamelauncher.
        installDoubleAppFallbackGuard(session);

        boolean globalBlacklistBypass = session.config().getBoolean(
                "game_safe_feature_gate", false);
        boolean shoulderEnabled = session.config().getBoolean(
                "game_shoulder_key_enabled", false)
                || session.config().getBoolean("game_assist_shoulder_enabled", false);
        boolean comboSpeedEnabled = session.config().getBoolean(
                "game_space_combo_speed_enabled", false);
        boolean comboEnabled = comboSpeedEnabled;
        boolean superResolutionEnabled = session.config().gameSuperResolutionUnlimitedApps();
        boolean suppressSuperResolutionToasts = session.config().getBoolean(
                "game_super_resolution_suppress_toasts", false);
        boolean audioEqualizerAllGames = session.config().gameAudioEqualizerAllGames();
        boolean forceOverlay = session.config().getBoolean("game_force_overlay_capability", false);
        if (!shoulderEnabled && !comboEnabled && !superResolutionEnabled && !forceOverlay
                && !globalBlacklistBypass
                && !suppressSuperResolutionToasts
                && !audioEqualizerAllGames) {
            session.log("GAME_FEATURES_DISABLED");
            return;
        }

        SuperResolutionToastPolicy.install(session, suppressSuperResolutionToasts);

        // GameHelperLine has its own hard-coded RedMagic blacklist. For
        // 王者荣耀 it returns true from this method and LineService stops
        // itself before the shoulder-key panel can be created. This process
        // uses the exact final gate, so bypass it here instead of relying on
        // GameLauncher/TGK hooks in another process.
        if (shoulderEnabled) {
            Class<?> lineBlacklist = session.findOptionalClass(
                    "cn.nubia.gamehelperline.utils.BlacklistUtils");
            if (lineBlacklist != null) {
                session.hook(lineBlacklist, "isDisableRangeLine",
                        chain -> Boolean.FALSE, String.class);
                session.log("GAME_SHOULDER_LINE_BLACKLIST_BYPASSED");
            }
        }
        Class<?> lineService = session.findOptionalClass(
                "cn.nubia.gamehelperline.LineService");
        if (forceOverlay || (shoulderEnabled && lineService != null)) {
            // Both shoulder-line support and the dedicated overlay option need
            // this permission result. Register it once for this process.
            session.hook(Settings.class, "canDrawOverlays",
                    chain -> Boolean.TRUE, Context.class);
        }
        if (shoulderEnabled && lineService != null) {
            session.hook(lineService, "isLineNotSupported",
                    chain -> Boolean.FALSE, String.class);
            session.hook(lineService, "isNotSupportedShowView",
                    chain -> Boolean.FALSE);

            session.hook(lineService, "onStartCommand", chain -> {
                Object intentObj = HookValues.arg(chain, 0);
                if (intentObj instanceof android.content.Intent) {
                    android.content.Intent intent = (android.content.Intent) intentObj;
                    String pkg = intent.getStringExtra("packageName");
                    if (pkg == null || pkg.isEmpty()) {
                        pkg = intent.getStringExtra("packagename");
                    }
                    if (pkg != null && !pkg.isEmpty()) {
                        lastKnownLinePackage = pkg;
                        intent.putExtra("packageName", pkg);
                        intent.putExtra("packagename", pkg);
                    }
                    String action = intent.getAction();
                    if ("cn.nubia.gamehelperline.ACTION_OPEN_LINE_MAIN_VIEW".equals(action)) {
                        Object owner = chain.getThisObject();
                        Object sceneController = HookValues.readField(owner, "mSceneController");
                        if (sceneController != null && pkg != null && !pkg.isEmpty()) {
                            Method setPkg = HookValues.findMethod(sceneController, "setCurrentPackageName", String.class);
                            if (setPkg != null) {
                                setPkg.invoke(sceneController, pkg);
                                session.log("LINE_SERVICE_OPEN_MAIN_SET_PKG pkg=" + pkg);
                            }
                        }
                    }
                }
                return chain.proceed();
            }, android.content.Intent.class, int.class, int.class);

            Class<?> pkgUtils = session.findOptionalClass("cn.nubia.gamehelperline.utils.PackageUtils");
            if (pkgUtils != null) {
                session.hook(pkgUtils, "getGamePkgList", chain -> {
                    Object orig = chain.proceed();
                    java.util.List<?> originalList = (orig instanceof java.util.List)
                            ? (java.util.List<?>) orig : java.util.Collections.emptyList();
                    java.util.ArrayList<Object> resultList = new java.util.ArrayList<>(originalList);
                    if (!resultList.contains("com.tencent.tmgp.sgame")) {
                        resultList.add("com.tencent.tmgp.sgame");
                    }
                    if (!resultList.contains("com.tencent.tmgp.dfm")) {
                        resultList.add("com.tencent.tmgp.dfm");
                    }
                    Context ctx = (Context) HookValues.arg(chain, 0);
                    if (ctx != null) {
                        try {
                            String enabledPkgs = Settings.Global.getString(
                                    ctx.getContentResolver(), "gamehelperline_enable_pkgs");
                            if (enabledPkgs != null && !enabledPkgs.isEmpty()) {
                                for (String pkg : enabledPkgs.split(",")) {
                                    String trimmed = pkg.trim();
                                    if (!trimmed.isEmpty() && !isIgnoredLinePackage(trimmed)
                                            && !resultList.contains(trimmed)) {
                                        resultList.add(trimmed);
                                    }
                                }
                            }
                        } catch (Throwable ignored) {}
                    }
                    return resultList;
                }, Context.class);
            }

            session.log("GAME_AUX_LINE_SUPPORT_CHECKS_BYPASSED");
        }

        if (!"cn.nubia.gamehelperline".equals(session.packageName())) {
            installSafeEntryHooks(session, shoulderEnabled, comboEnabled, comboSpeedEnabled,
                    superResolutionEnabled, audioEqualizerAllGames, forceOverlay, globalBlacklistBypass);
            session.log("GAME_LAUNCHER_SAFE_ENTRY_HOOKS_INSTALLED");
        }
    }

    private static void installSafeEntryHooks(
            HookSession session, boolean shoulderEnabled, boolean comboEnabled,
            boolean comboSpeedEnabled, boolean superResolutionEnabled,
            boolean audioEqualizerAllGames,
            boolean forceOverlay, boolean globalBlacklistBypass) {
        Class<?> featureUtil = session.findOptionalClass(
                "cn.nubia.common.util.FeatureUtil");
        if (featureUtil != null && (shoulderEnabled || comboEnabled)) {
            session.hook(featureUtil, "supportGameKey", chain -> Boolean.TRUE);
            session.log("GAME_SPACE_GAME_KEY_ENTRY_ENABLED");
        }

        Class<?> gameSpaceConfig = session.findOptionalClass(
                "cn.nubia.common.config.GameSpaceConfig");
        if (gameSpaceConfig != null && (shoulderEnabled || comboEnabled)) {
            session.hook(gameSpaceConfig, "supportGameKey", chain -> Boolean.TRUE);
        }

        Class<?> controlPanelFeatures = session.findOptionalClass(
                "cn.nubia.gamelauncher.gamecontrolpanel.utils.ControlPanelFeatureHelper");
        if (controlPanelFeatures != null && (shoulderEnabled || comboEnabled)) {
            // This is the concrete shoulder-key capability gate used by the
            // allocation panel. It is deliberately opt-in and feature-scoped.
            session.hook(controlPanelFeatures, "isTouchGameKeySupported",
                    chain -> Boolean.TRUE);
            // The OEM precision/quick-turn tile has a hard-coded game list
            // that contains DFM but omits 王者荣耀. Expose the tile while
            // leaving its per-game on/off setting in Settings.Global intact.
            session.hook(controlPanelFeatures, "supportPrecisionByFeature",
                    chain -> Boolean.TRUE, String.class);
        }

        Class<?> superResolution = session.findOptionalClass(
                "cn.nubia.gamelauncher.gamecontrolpanel.superresolution.SuperResolutionHelper");
        if (superResolution != null && superResolutionEnabled) {
            session.hook(superResolution, "supportSuperResolution",
                    chain -> Boolean.TRUE);
            session.hook(superResolution, "supportSuperResolutionByPkgName",
                    chain -> Boolean.TRUE, String.class);
            // The OEM helper uses this list to populate the settings dialog.
            // Its own DEFAULT_SUPPORT_ITEM is exactly these two gears.
            session.hook(superResolution, "getSupportResolutionGear", chain -> {
                Object result = chain.proceed();
                if (!(result instanceof String[]) || ((String[]) result).length == 0) {
                    return new String[]{"1116", "1440"};
                }
                return result;
            }, String.class);
            session.hook(superResolution, "openSuperResolution", chain -> {
                // SuperResolutionHelper in GameLauncher handles legacy MASO only.
                // Do not write game_gfrc_mode here; GFRC is managed solely by
                // SuperResolutionViewController in GameAssist and Cube_GfrcModeCtrl.
                Object pkg = HookValues.arg(chain, 1);
                if (pkg instanceof String && !((String) pkg).isEmpty()) {
                    applyLegacyMasoProperties((String) pkg);
                }
                return chain.proceed();
            }, Context.class, String.class, int.class);
            session.log("GAME_SUPER_RESOLUTION_ALL_APPS_ENABLED");
        }

        if (audioEqualizerAllGames) {
            Class<?> cpUtils = session.findOptionalClass(
                    "cn.nubia.gamelauncher.gamecontrolpanel.utils.Utils");
            if (cpUtils != null) {
                session.hook(cpUtils, "isDtsSupportedForUid",
                        chain -> Boolean.TRUE, Context.class, int.class);
            }
            session.log("GAME_LAUNCHER_AUDIO_EQUALIZER_ALL_GAMES_ENABLED");
        }

        Class<?> tgkHelper = session.findOptionalClass("cn.nubia.tgk.TgkHelper");
        if (tgkHelper != null && (shoulderEnabled || comboEnabled)) {
            for (Method method : session.findMethods(tgkHelper, "disableTgkFunction")) {
                session.hook(method, chain -> Boolean.FALSE);
            }
            for (Method method : session.findMethods(tgkHelper, "getTgkDisableOpt")) {
                session.hook(method, chain -> Integer.valueOf(0));
            }
            session.log("GAME_KEY_ENTRY_RESTRICTIONS_DISABLED");
        }

        if (shoulderEnabled) {
            int rapidFireMultiplier = HookValues.clamp(session.config().getInt(
                    "game_shoulder_rapid_fire_multiplier", 2), 1, 3);
            if (rapidFireMultiplier > 1) {
                // TGK's stock selector submits 2 / 5 / 10 for low / medium /
                // high. The first argument identifies the key; the second is
                // the repeat count. Scale only the repeat count so the mapped
                // key stays intact (high defaults to 20).
                Class<?> inputManager = session.findOptionalClass(
                        "android.hardware.input.InputManager");
                session.hook(inputManager, "setTgkRapidFireCount", chain -> {
                    int fireCount = HookValues.intArg(chain, 1, 0);
                    if (fireCount <= 0 || fireCount > 10) {
                        return chain.proceed();
                    }
                    int boostedCount = Math.min(30, fireCount * rapidFireMultiplier);
                    return HookValues.proceedWithArgument(chain, 1, boostedCount);
                }, int.class, int.class);
                session.log("GAME_SHOULDER_RAPID_FIRE_RATE_ENABLED multiplier="
                        + rapidFireMultiplier);
            }
        }

        Class<?> tgkMap = session.findOptionalClass("cn.nubia.tgk.TgkMapView");
        if (tgkMap != null && (shoulderEnabled || comboEnabled)) {
            session.hook(tgkMap, "getGameKeyLinkMotionState", chain -> {
                Object result = chain.proceed();
                HookValues.writeField(chain.getThisObject(), Boolean.TRUE,
                        "mSupportedGameKeyLink", "supportedGameKeyLink",
                        "mGameKeyLinkSupported", "gameKeyLinkSupported");
                return result;
            });
        }

        Class<?> pluginConfig = session.findOptionalClass(
                "cn.nubia.gamelauncher.gamecontrolpanel.config.PluginConfig");
        if (pluginConfig != null) {
            session.hook(pluginConfig, "getBlackList", chain -> {
                Object result = chain.proceed();
                Object key = HookValues.arg(chain, 1);
                if (key instanceof String && isSafeEntryFeature(
                        (String) key, shoulderEnabled, comboEnabled, superResolutionEnabled,
                        audioEqualizerAllGames, globalBlacklistBypass)) {
                    return (globalBlacklistBypass || (audioEqualizerAllGames && "sound_effect".equals(key)))
                            ? emptyBlacklistLike(result)
                            : HookValues.removeKnownPackages(result);
                }
                return result;
            }, Context.class, String.class);
            if (audioEqualizerAllGames) {
                session.hook(pluginConfig, "getWhiteList", chain -> {
                    Object key = HookValues.arg(chain, 1);
                    if ("sound_effect".equals(key)) {
                        return emptyBlacklistLike(chain.proceed());
                    }
                    return chain.proceed();
                }, Context.class, String.class);
            }
        }

        if (comboSpeedEnabled) {
            int speedRate = HookValues.clamp(
                    session.config().getInt("game_space_combo_speed_rate", 1), 1, 10);
            if (speedRate > 1) {
                session.hook(Handler.class, "sendMessageDelayed", chain -> {
                    Object owner = chain.getThisObject();
                    if (owner != null && owner.getClass().getName().contains("tgk")) {
                        long delay = HookValues.longArg(chain, 1, 0L);
                        if (delay > 0) {
                            return HookValues.proceedWithArgument(chain, 1, Math.max(1L, delay / speedRate));
                        }
                    }
                    return chain.proceed();
                }, Message.class, long.class);

                session.hook(Handler.class, "sendEmptyMessageDelayed", chain -> {
                    Object owner = chain.getThisObject();
                    if (owner != null && owner.getClass().getName().contains("tgk")) {
                        long delay = HookValues.longArg(chain, 1, 0L);
                        if (delay > 0) {
                            return HookValues.proceedWithArgument(chain, 1, Math.max(1L, delay / speedRate));
                        }
                    }
                    return chain.proceed();
                }, int.class, long.class);
                session.log("GAME_COMBO_SPEED_ACCELERATION_APPLIED rate=" + speedRate);
            }
        }

        if (forceOverlay) {
            if (featureUtil != null && !session.findMethods(featureUtil, "windowReplyEnable").isEmpty()) {
                session.hook(featureUtil, "windowReplyEnable", chain -> Boolean.TRUE);
            }
            Class<?> gameHelperController = session.findOptionalClass(
                    "cn.nubia.gamelauncher.aimhelper.GameHelperController");
            if (gameHelperController != null) {
                session.hook(gameHelperController, "canDrawOverlays", chain -> Boolean.TRUE);
            }
            Class<?> quickHideFloat = session.findOptionalClass(
                    "cn.nubia.gamelauncher.aimhelper.QuickHideFloatView");
            if (quickHideFloat != null) {
                session.hook(quickHideFloat, "canDrawOverlays", chain -> Boolean.TRUE);
            }
            if (controlPanelFeatures != null) {
                for (String legacyName : new String[]{
                        "isFloatAppSupported", "isSupportFloatWindow", "isSupportAppFloat"
                }) {
                    for (Method m : session.findMethods(controlPanelFeatures, legacyName)) {
                        session.hook(m, chain -> Boolean.TRUE);
                    }
                }
            }
            session.log("GAME_FORCE_OVERLAY_CAPABILITY_ENABLED");
        }
    }

    private static boolean isSafeEntryFeature(
            String feature, boolean shoulderEnabled, boolean comboEnabled,
            boolean superResolutionEnabled, boolean audioEqualizerAllGames,
            boolean globalBlacklistBypass) {
        if (globalBlacklistBypass) {
            return true;
        }
        if ("range_line".equals(feature)) {
            return shoulderEnabled;
        }
        if ("keylink".equals(feature) || "touch_long_keylink_point".equals(feature)) {
            return comboEnabled;
        }
        if ("sound_effect".equals(feature)) {
            return audioEqualizerAllGames;
        }
        return superResolutionEnabled
                && ("super_resolution".equals(feature)
                || "super_resolution_old".equals(feature));
    }

    private static void applyLegacyMasoProperties(String pkg) {
        try {
            Class<?> sysProp = Class.forName("android.os.SystemProperties");
            Method setMethod = sysProp.getMethod("set", String.class, String.class);
            Method getMethod = sysProp.getMethod("get", String.class, String.class);
            String suffix = pkg.length() > 25 ? pkg.substring(pkg.length() - 25) : pkg;
            setMethod.invoke(null, "persist.maso." + suffix, "2");
            String currentMagic = (String) getMethod.invoke(null, "persist.magic.super.resolution", "");
            if (currentMagic == null || !currentMagic.contains(pkg + ":")) {
                String newMagic = (currentMagic == null || currentMagic.isEmpty())
                        ? (pkg + ":2,") : (currentMagic + pkg + ":2,");
                setMethod.invoke(null, "persist.magic.super.resolution", newMagic);
            }
        } catch (Throwable ignored) {
        }
    }

    private static Object emptyBlacklistLike(Object value) {
        if (value instanceof String[]) {
            return new String[0];
        }
        if (value instanceof java.util.Set<?>) {
            return new java.util.HashSet<>();
        }
        if (value instanceof java.util.Collection<?>) {
            return new java.util.ArrayList<>();
        }
        return value;
    }

    private static void installDoubleAppFallbackGuard(HookSession session) {
        Class<?> apmMifavor = session.findOptionalClass(
                "android.app.ApplicationPackageManagerMifavor");
        if (apmMifavor == null) {
            return;
        }
        session.hook(apmMifavor, "needFallbackForDoubleLayInner", chain -> {
            int callingUserId = Binder.getCallingUid() / 100000;
            if (callingUserId != 999) {
                return Boolean.FALSE;
            }
            return chain.proceed();
        }, Context.class, String.class, int.class);
        session.log("GAME_LAUNCHER_DOUBLE_APP_FALLBACK_GUARDED");
    }

    private static boolean isIgnoredLinePackage(String pkg) {
        if (pkg == null || pkg.isEmpty()) return true;
        return "com.zte.mifavor.launcher".equals(pkg)
                || "cn.nubia.gamelauncher".equals(pkg)
                || "com.android.systemui".equals(pkg)
                || "dev.lackluster.redmagichelper".equals(pkg)
                || "cn.nubia.gameassist".equals(pkg)
                || "cn.nubia.gamehelperline".equals(pkg);
    }
}
