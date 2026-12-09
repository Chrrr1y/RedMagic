package dev.lackluster.redmagichelper.hook.adapters;

import android.content.Context;
import android.os.Bundle;
import android.provider.Settings;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import dev.lackluster.redmagichelper.hook.HostAdapter;
import dev.lackluster.redmagichelper.hook.HookSession;
import dev.lackluster.redmagichelper.util.GfrcCapabilityPolicy;
import dev.lackluster.redmagichelper.util.GfrcInputFramePolicy;
import io.github.libxposed.api.XposedInterface;

/** Android/system-server hooks for API 36 with candidate-based OEM fallbacks. */
public final class SystemServerAdapter implements HostAdapter {
    private static final String GFRC_DATA_CONTROLLER_CLASS =
            "cn.nubia.server.cube.datacenter.f0";
    private static final String CUBE_SYSTEM_SERVICE_CLASS =
            "cn.nubia.server.cube.CubeService";
    private static final ThreadLocal<Integer> IN_INTERP_REFRESH_EVENT =
            ThreadLocal.withInitial(() -> 0);
    private static final ThreadLocal<Context> ACTIVE_GFRC_CTRL_CONTEXT =
            new ThreadLocal<>();

    @Override
    public void install(HookSession session) {
        if (session.config().getBoolean("remove_alert_windows_notification", false)) {
            Class<?> notification = session.findClass("com.android.server.wm.AlertWindowNotification");
            session.hook(notification, "post", chain -> null);
            session.hook(notification, "onPostNotification", chain -> null);
        }

        if (session.config().getBoolean("volume_disable_safety_warning", false)) {
            Class<?> soundDose = session.findClass(
                    "com.android.server.audio.SoundDoseHelper",
                    "com.android.server.audio.AudioService$SoundDoseHelper",
                    "com.android.server.audio.AudioService"
            );
            session.hook(soundDose, "checkSafeMediaVolume", chain -> {
                Object original = chain.proceed();
                return isBooleanReturn(chain) ? Boolean.TRUE : original;
            });
            session.hook(soundDose, "raiseVolumeDisplaySafeMediaVolume", chain -> null);
            session.hook(soundDose, "willDisplayWarningAfterCheckVolume", chain -> Boolean.FALSE);
            Class<?> audioService = session.findClass("com.android.server.audio.AudioService");
            // Recent builds keep this gate only in SoundDoseHelper.  Hook the
            // legacy AudioService declaration only when a vendor build still
            // exposes it, otherwise avoid a false capability warning.
            if (!session.findMethods(audioService, "checkSafeMediaVolume").isEmpty()) {
                session.hook(audioService, "checkSafeMediaVolume", chain -> {
                    Object original = chain.proceed();
                    return isBooleanReturn(chain) ? Boolean.TRUE : original;
                });
            }
        }

        boolean disableSecure = session.config().getBoolean("disable_flag_secure", false);
        boolean disableSecureEnhanced = session.config().getBoolean(
                "disable_flag_secure_enhanced", false);
        if (disableSecure || disableSecureEnhanced) {
            Class<?> windowState = session.findClass(
                    "com.android.server.wm.WindowState",
                    "com.android.server.wm.WindowStateAnimator"
            );
            session.hook(windowState, "isSecureLocked", chain -> {
                Object original = chain.proceed();
                if (HookValues.stackContainsMethod(
                        "setInitialSurfaceControlProperties", "createSurfaceLocked")) {
                    return original;
                }
                return Boolean.FALSE;
            });

            if (disableSecureEnhanced) {
                Class<?> buffer = session.findClass(
                        "android.window.ScreenCapture$ScreenshotHardwareBuffer");
                session.hook(buffer, "containsSecureLayers", chain -> Boolean.FALSE);
                // API 36 on this ROM folded the internal entry points into
                // ScreenCapture and no longer ships ScreenCaptureInternal.
                // Keep this optional so the valid ScreenCapture hooks below
                // remain usable without a false capability failure.
                Class<?> captureInternal = session.findOptionalClass(
                        "android.window.ScreenCaptureInternal");
                Class<?> capture = session.findClass("android.window.ScreenCapture");
                installCapturePolicyHooks(session, captureInternal);
                installCapturePolicyHooks(session, capture);
            }
        }

        if (session.config().getBoolean("android_remove_intent_hijack_content", false)) {
            // RedMagicOS 11 moved the vendor CTS decision into the companion
            // hook class; older releases put it directly on ResolveIntentHelper.
            Class<?> resolver = session.findClass(
                    "com.android.server.pm.ResolveIntentHelperHook",
                    "com.android.server.pm.ResolveIntentHelper");
            session.hook(resolver, "isCtsTesting", chain -> Boolean.TRUE);
        }

        if (session.config().getBoolean("remove_restrictions_window", false)) {
            Class<?> replyUtils = session.findOptionalClass("android.app.WindowReplyUtils");
            if (replyUtils != null) {
                session.hook(replyUtils, "isForceSupportWhiteListForWR", chain -> Boolean.TRUE);
            }
            Class<?> atm = session.findOptionalClass("com.android.server.wm.ActivityTaskManagerService");
            if (atm != null) {
                session.hookAny(atm, new String[]{
                        "isSupportFreeformWindow", "supportMultiWindow", "isSupportSplitScreen"
                }, chain -> Boolean.TRUE);
            }
            Class<?> task = session.findOptionalClass("com.android.server.wm.Task");
            if (task != null) {
                session.hook(task, "isResizeable", chain -> Boolean.TRUE);
            }
            Class<?> zteFeature = session.findOptionalClass("android.util.ZteFeature");
            if (zteFeature != null) {
                session.hook(zteFeature, "isSupportFreeform", chain -> Boolean.TRUE);
            }
        }
        if (session.config().getBoolean("remove_restrictions_window_number", false)) {
            Class<?> atm = session.findOptionalClass("com.android.server.wm.ActivityTaskManagerService");
            if (atm != null) {
                session.hook(atm, "isReachWrMaxSizeForMulti", chain -> Boolean.FALSE);
            }
        }

        if (session.config().getBoolean("system_framework_lock_screen_timeout", false)) {
            Class<?> power = session.findClass("com.android.server.power.PowerManagerService");
            int timeout = Math.max(1, session.config().getInt(
                    "system_framework_lock_screen_timeout_value", 10));
            long timeoutMillis = timeout * 60_000L;
            // Android 16's vendor service has two real declarations: the
            // framework calculation receives two long values, while the ZTE
            // policy path is a separate no-arg method. Hook whichever
            // declaration the ROM exposes, and retain the old no-arg path for
            // earlier builds without generating a false missing-method log.
            if (!session.findMethods(power, "getScreenOffTimeoutLocked",
                    long.class, long.class).isEmpty()) {
                session.hook(power, "getScreenOffTimeoutLocked",
                        chain -> timeoutMillis, long.class, long.class);
            }
            for (Method method : session.findMethods(power, "getScreenOffTimeoutLockedZte")) {
                if (method.getParameterTypes().length == 0) {
                    session.hook(method, chain -> timeoutMillis);
                }
            }
            for (Method method : session.findMethods(power, "getScreenOffTimeoutLocked")) {
                if (method.getParameterTypes().length == 0) {
                    session.hook(method, chain -> timeoutMillis);
                }
            }
        }

        boolean superResolutionUnlimited = session.config().gameSuperResolutionUnlimitedApps();
        if (superResolutionUnlimited) {
            setSystemProperty("vendor.gpp.allgame.enable", "1");
            setSystemProperty("vendor.gpp.dynamic.settings.enable", "1");

            // 1. Framework client wrapper.
            Class<?> trigger = session.findOptionalClass(
                    "com.zte.performance.mindsync.MindSyncManager$Trigger");
            if (trigger != null) {
                session.hook(trigger, "getGfrcCapByPkg", chain -> {
                    Object original = chain.proceed();
                    int capability = original instanceof Integer ? (Integer) original : 0;
                    return GfrcCapabilityPolicy.includeUltraModes(capability);
                }, String.class);
            }

            // 2. Actual Binder endpoint in services.jar (always loaded at boot,
            // immune to cubeserver.jar dynamic loading and R8 class renames).
            Class<?> mindSyncStub = session.findOptionalClass(
                    "com.android.server.am.MindSyncService$1");
            if (mindSyncStub != null) {
                session.hook(mindSyncStub, "getGfrcCapByPkg", chain -> {
                    Object original = chain.proceed();
                    int capability = original instanceof Integer ? (Integer) original : 0;
                    return GfrcCapabilityPolicy.includeUltraModes(capability);
                }, String.class);
            }

            // 3. Allow ScreenRefreshRateController to switch to 120Hz/144Hz for
            // frame interpolation even when the app is not in GameDetector's list.
            Class<?> refreshRateCtrl = session.findOptionalClass(
                    "com.android.server.am.ScreenRefreshRateController");
            if (refreshRateCtrl != null) {
                session.hook(refreshRateCtrl, "processInterpEvent", chain -> {
                    int interp = HookValues.intArg(chain, 1, 0);
                    if (interp <= 0) {
                        return chain.proceed();
                    }
                    int depth = IN_INTERP_REFRESH_EVENT.get();
                    IN_INTERP_REFRESH_EVENT.set(depth + 1);
                    try {
                        return chain.proceed();
                    } finally {
                        IN_INTERP_REFRESH_EVENT.set(depth);
                    }
                }, String.class, int.class);
                session.hook(refreshRateCtrl, "isGameApp", chain -> {
                    if (IN_INTERP_REFRESH_EVENT.get() > 0) {
                        return Boolean.TRUE;
                    }
                    return chain.proceed();
                }, String.class);
            }

            // 4. Prevent Cube_GfrcModeCtrl (N.noteResumingActivityEvent / onWindowFreeToFull)
            // from calling disableGfrcAsync() on apps not registered in GameLauncher whenever
            // the app has an active enabled entry in Settings.Global.game_gfrc_mode.
            Class<?> gameDetector = session.findOptionalClass(
                    "com.android.server.scene.GameDetector");
            if (gameDetector != null) {
                session.hook(gameDetector, "isInGameLauncher", chain -> {
                    Object orig = chain.proceed();
                    if (Boolean.TRUE.equals(orig)) {
                        return Boolean.TRUE;
                    }
                    Context gfrcCtx = ACTIVE_GFRC_CTRL_CONTEXT.get();
                    if (gfrcCtx != null) {
                        String pkg = HookValues.stringArg(chain, 0);
                        if (hasActiveGfrcSetting(gfrcCtx, pkg)) {
                            return Boolean.TRUE;
                        }
                    }
                    return orig;
                }, String.class);
            }

            session.log("SYSTEM_SERVER_SUPER_RESOLUTION_ALL_APPS_ENABLED");
        } else if (session.config().hasRemotePreferences()) {
            setSystemProperty("vendor.gpp.allgame.enable", "0");
        }

        // cubeserver.jar is loaded dynamically when SystemServiceManager starts CubeService.
        // Defer ALL Cube GFRC hooks (capability E/N, resume gate N, and SM8750 input limit f0)
        // through this single CubeService start hook.
        installCubeServerHooks(session, superResolutionUnlimited);

        boolean gameOverlayAllowed = session.config().getBoolean(
                "game_force_overlay_capability", false);
        if (gameOverlayAllowed) {
            Class<?> appOpsService = session.findOptionalClass("com.android.server.appop.AppOpsService");
            if (appOpsService != null) {
                for (Method m : session.findMethods(appOpsService, "checkOperation")) {
                    session.hook(m, chain -> {
                        Object codeObj = HookValues.arg(chain, 0);
                        Object pkgObj = HookValues.arg(chain, 2);
                        if (codeObj instanceof Integer && pkgObj instanceof String) {
                            int code = (Integer) codeObj;
                            String pkg = (String) pkgObj;
                            if (code == 24 && isGameOverlayPackage(pkg)) {
                                return 0; // AppOpsManager.MODE_ALLOWED
                            }
                        }
                        return chain.proceed();
                    });
                }
                for (Method m : session.findMethods(appOpsService, "noteOperation")) {
                    session.hook(m, chain -> {
                        Object codeObj = HookValues.arg(chain, 0);
                        Object pkgObj = HookValues.arg(chain, 2);
                        if (codeObj instanceof Integer && pkgObj instanceof String) {
                            int code = (Integer) codeObj;
                            String pkg = (String) pkgObj;
                            if (code == 24 && isGameOverlayPackage(pkg)) {
                                if (chain.getExecutable() instanceof Method && ((Method) chain.getExecutable()).getReturnType() == int.class) {
                                    return 0; // AppOpsManager.MODE_ALLOWED
                                }
                            }
                        }
                        return chain.proceed();
                    });
                }
            }
        }

        session.log("SYSTEM_SERVER_CAPABILITY_SCAN_COMPLETE");
    }

    private static boolean isGameOverlayPackage(String pkg) {
        return "cn.nubia.gamehelperline".equals(pkg)
                || "cn.nubia.gameassist".equals(pkg)
                || "cn.zte.gamefloat".equals(pkg);
    }

    private static boolean isBooleanReturn(XposedInterface.Chain chain) {
        if (!(chain.getExecutable() instanceof java.lang.reflect.Method)) {
            return false;
        }
        Class<?> returnType = ((java.lang.reflect.Method) chain.getExecutable()).getReturnType();
        return returnType == boolean.class || returnType == Boolean.class;
    }

    private static void installCapturePolicyHooks(HookSession session, Class<?> capture) {
        session.hook(capture, "nativeCaptureDisplay", chain -> {
            forceCaptureArgsPolicy(chain);
            return chain.proceed();
        });
        session.hook(capture, "nativeCaptureLayers", chain -> {
            forceCaptureArgsPolicy(chain);
            return chain.proceed();
        });
    }

    private static void forceCaptureArgsPolicy(XposedInterface.Chain chain) {
        for (Object arg : chain.getArgs()) {
            if (arg == null) {
                continue;
            }
            java.lang.reflect.Field policy = HookValues.findField(arg, "mSecureContentPolicy");
            if (policy != null) {
                try {
                    policy.set(arg, 1);
                } catch (Throwable ignored) {
                    // The field is optional across API 35/36 vendor builds.
                }
            }
        }
    }

    private static void setSystemProperty(String key, String value) {
        try {
            Class<?> sysProp = Class.forName("android.os.SystemProperties");
            Method setMethod = sysProp.getMethod("set", String.class, String.class);
            setMethod.invoke(null, key, value);
        } catch (Throwable ignored) {
        }
    }

    private static String readSystemProperty(String key) {
        try {
            Class<?> properties = Class.forName("android.os.SystemProperties");
            Method get = properties.getMethod("get", String.class, String.class);
            Object value = get.invoke(null, key, "");
            return value instanceof String ? (String) value : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    /**
     * Checks whether pkg currently has an active (enabled + non-zero upscale or interp) entry
     * in Settings.Global.game_gfrc_mode, matching Cube_GfrcModeCtrl's exact digit decoding.
     */
    private static boolean hasActiveGfrcSetting(Context context, String pkg) {
        if (context == null || pkg == null || pkg.isEmpty()) {
            return false;
        }
        try {
            String raw = Settings.Global.getString(context.getContentResolver(), "game_gfrc_mode");
            if (raw == null || raw.isEmpty() || !raw.contains(pkg)) {
                return false;
            }
            for (String entry : raw.split(",")) {
                if (entry == null) {
                    continue;
                }
                String trimmed = entry.trim();
                int plus = trimmed.indexOf('+');
                if (plus <= 0 || !pkg.equals(trimmed.substring(0, plus).trim())) {
                    continue;
                }
                int code = Integer.parseInt(trimmed.substring(plus + 1).trim());
                int rawSwitch = code % 10;
                int enabled = rawSwitch >= 8 ? rawSwitch - 8
                        : (rawSwitch >= 5 ? rawSwitch - 5 : rawSwitch);
                int interp = (code / 10) % 10;
                int upscale = (code / 100) % 10;
                return enabled == 1 && (interp != 0 || upscale != 0);
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static void installCubeServerHooks(
            HookSession session,
            boolean superResolutionUnlimited
    ) {
        String socModel = readSystemProperty("ro.soc.model");
        boolean needSm8750Limit = "SM8750".equals(socModel);
        if (!superResolutionUnlimited && !needSm8750Limit) {
            return;
        }

        AtomicBoolean cubeHooksInstalled = new AtomicBoolean();
        Class<?> cubeService = session.findOptionalClass(CUBE_SYSTEM_SERVICE_CLASS);
        if (cubeService != null) {
            installCubeHooksWithClassLoader(
                    session, cubeService, cubeService.getClassLoader(),
                    superResolutionUnlimited, socModel, cubeHooksInstalled);
            return;
        }

        session.log("SYSTEM_SERVER_CUBE_HOOKS_DEFERRED_UNTIL_CUBE_START");
        Class<?> serviceManager = session.findOptionalClass(
                "com.android.server.SystemServiceManager");
        if (serviceManager == null) {
            session.log("SYSTEM_SERVER_GFRC_SERVICE_START_HOOK_UNAVAILABLE");
            return;
        }
        session.hook(serviceManager, "startService", chain -> {
            Object serviceArg = HookValues.arg(chain, 0);
            Object result = chain.proceed();
            if (!(serviceArg instanceof Class<?>)
                    || !CUBE_SYSTEM_SERVICE_CLASS.equals(((Class<?>) serviceArg).getName())
                    || cubeHooksInstalled.get()) {
                return result;
            }

            Class<?> loadedCubeService = (Class<?>) serviceArg;
            ClassLoader cubeClassLoader = loadedCubeService.getClassLoader();
            if (cubeClassLoader == null) {
                cubeClassLoader = session.classLoader();
            }
            installCubeHooksWithClassLoader(
                    session, loadedCubeService, cubeClassLoader,
                    superResolutionUnlimited, socModel, cubeHooksInstalled);
            return result;
        }, Class.class);
        session.log("SYSTEM_SERVER_GFRC_CUBE_START_HOOKED");
    }

    private static void installCubeHooksWithClassLoader(
            HookSession session,
            Class<?> cubeServiceClass,
            ClassLoader cubeClassLoader,
            boolean superResolutionUnlimited,
            String socModel,
            AtomicBoolean installed
    ) {
        if (!installed.compareAndSet(false, true)) {
            return;
        }
        if (superResolutionUnlimited) {
            setSystemProperty("vendor.gpp.allgame.enable", "1");
            setSystemProperty("vendor.gpp.dynamic.settings.enable", "1");

            // Structurally discover CubeSystemInternal impl (cn.nubia.server.cube.cpuperf.E)
            // and Cube_GfrcModeCtrl (cn.nubia.server.cube.plugs.N) so R8 renames across OTAs
            // do not break the hook.
            Class<?> cubePerfClass = resolveCubePerfClass(cubeServiceClass, cubeClassLoader);
            if (cubePerfClass != null) {
                session.hook(cubePerfClass, "getGfrcCapByPkg", chain -> {
                    Object original = chain.proceed();
                    int capability = original instanceof Integer ? (Integer) original : 0;
                    return GfrcCapabilityPolicy.includeUltraModes(capability);
                }, String.class);
                session.log("SYSTEM_SERVER_CUBE_PERF_HOOKED class=" + cubePerfClass.getName());
            }

            Class<?> gfrcCtrlClass = resolveCubeGfrcCtrlClass(cubePerfClass, cubeClassLoader);
            if (gfrcCtrlClass != null) {
                // Capability lookup: unique public int(String) method (j in current build).
                session.hookStructural(gfrcCtrlClass, new String[]{"j"},
                        int.class, Boolean.FALSE, chain -> {
                            Object original = chain.proceed();
                            int capability = original instanceof Integer ? (Integer) original : 0;
                            return GfrcCapabilityPolicy.includeUltraModes(capability);
                        }, String.class);

                // Unobfuscated interface callbacks: expose N's Context via ThreadLocal so our
                // GameDetector.isInGameLauncher hook keeps GFRC alive for non-GameLauncher apps.
                session.hook(gfrcCtrlClass, "noteResumingActivityEvent", chain -> {
                    Object ctxObj = HookValues.readFieldByType(
                            chain.getThisObject(), Context.class, "b");
                    Context prev = ACTIVE_GFRC_CTRL_CONTEXT.get();
                    if (ctxObj instanceof Context) {
                        ACTIVE_GFRC_CTRL_CONTEXT.set((Context) ctxObj);
                    }
                    try {
                        return chain.proceed();
                    } finally {
                        ACTIVE_GFRC_CTRL_CONTEXT.set(prev);
                    }
                }, Bundle.class);

                session.hook(gfrcCtrlClass, "onWindowFreeToFull", chain -> {
                    Object ctxObj = HookValues.readFieldByType(
                            chain.getThisObject(), Context.class, "b");
                    Context prev = ACTIVE_GFRC_CTRL_CONTEXT.get();
                    if (ctxObj instanceof Context) {
                        ACTIVE_GFRC_CTRL_CONTEXT.set((Context) ctxObj);
                    }
                    try {
                        return chain.proceed();
                    } finally {
                        ACTIVE_GFRC_CTRL_CONTEXT.set(prev);
                    }
                }, int.class, int.class, String.class, String.class);

                session.log("SYSTEM_SERVER_CUBE_GFRC_CTRL_HOOKED class=" + gfrcCtrlClass.getName());
            }
        }

        if ("SM8750".equals(socModel)) {
            try {
                Class<?> gfrcData = Class.forName(
                        GFRC_DATA_CONTROLLER_CLASS, false, cubeClassLoader);
                installSm8750GfrcInputLimitHook(session, gfrcData, socModel);
            } catch (Throwable error) {
                session.log("SYSTEM_SERVER_GFRC_DATA_CLASS_UNAVAILABLE_AFTER_CUBE_START type="
                        + error.getClass().getSimpleName());
            }
        }
    }

    private static Class<?> resolveCubePerfClass(
            Class<?> cubeServiceClass,
            ClassLoader cubeClassLoader
    ) {
        if (cubeServiceClass != null) {
            try {
                Class<?> cubeInternal = Class.forName(
                        "com.zte.internal.cube.CubeSystemInternal", false, cubeClassLoader);
                for (Field field : cubeServiceClass.getDeclaredFields()) {
                    if (cubeInternal.isAssignableFrom(field.getType())
                            && !field.getType().isInterface()) {
                        return field.getType();
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        try {
            return Class.forName("cn.nubia.server.cube.cpuperf.E", false, cubeClassLoader);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Class<?> resolveCubeGfrcCtrlClass(
            Class<?> cubePerfClass,
            ClassLoader cubeClassLoader
    ) {
        if (cubePerfClass != null) {
            try {
                Class<?> commonListener = Class.forName(
                        "com.android.server.scene.SysInfoUtils$CommonEventListener",
                        false, cubeClassLoader);
                Class<?> freeformListener = Class.forName(
                        "com.android.server.scene.SysInfoUtils$WindowFreeFormEventListener",
                        false, cubeClassLoader);
                for (Field field : cubePerfClass.getDeclaredFields()) {
                    Class<?> fieldType = field.getType();
                    if (!fieldType.isInterface()
                            && commonListener.isAssignableFrom(fieldType)
                            && freeformListener.isAssignableFrom(fieldType)) {
                        return fieldType;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        try {
            return Class.forName("cn.nubia.server.cube.plugs.N", false, cubeClassLoader);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void installSm8750GfrcInputLimitHook(
            HookSession session,
            Class<?> gfrcData,
            String socModel
    ) {
        List<Method> methods = session.findMethods(
                gfrcData, "getData", int.class, String[].class);
        if (methods.isEmpty()) {
            session.log("SYSTEM_SERVER_GFRC_DATA_API_MISSING");
            return;
        }
        Set<String> loggedPackages = ConcurrentHashMap.newKeySet();

        for (Method method : methods) {
            session.hook(method, chain -> {
                Object original = chain.proceed();
                if (!(original instanceof Integer)) {
                    return original;
                }
                Object owner = chain.getThisObject();
                int gfrcEnabled = HookValues.readIntField(owner, -1, "b");
                int interpolationRate = HookValues.readIntField(owner, -1, "c");
                int adjusted = GfrcInputFramePolicy.adjustUltraInputLimit(
                        socModel,
                        HookValues.intArg(chain, 0, -1),
                        ((Integer) original).intValue(),
                        gfrcEnabled,
                        interpolationRate);
                if (adjusted == ((Integer) original).intValue()) {
                    return original;
                }
                Object packageArg = HookValues.arg(chain, 1);
                String pkg = packageArg instanceof String[] && ((String[]) packageArg).length > 0
                        ? ((String[]) packageArg)[0] : "unknown";
                if (loggedPackages.add(pkg)) {
                    session.log("SYSTEM_SERVER_GFRC_ULTRA_INPUT_LIMIT pkg=" + pkg
                            + " interp=" + interpolationRate + " from=" + original
                            + " to=" + adjusted);
                }
                return Integer.valueOf(adjusted);
            });
        }
        session.log("SYSTEM_SERVER_GFRC_SM8750_ULTRA_LIMIT_HOOKED");
    }
}
