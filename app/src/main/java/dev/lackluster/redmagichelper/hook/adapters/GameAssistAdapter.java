package dev.lackluster.redmagichelper.hook.adapters;

import android.content.Context;
import android.provider.Settings;
import android.view.View;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import dev.lackluster.redmagichelper.hook.HostAdapter;
import dev.lackluster.redmagichelper.hook.HookSession;
import dev.lackluster.redmagichelper.util.GfrcCapabilityPolicy;

/** Game-assistant and game-helper capability hooks. */
public final class GameAssistAdapter implements HostAdapter {
    private static final ThreadLocal<String> ACTIVE_SR_PACKAGE = new ThreadLocal<>();
    private static final ThreadLocal<Integer> IN_SR_TILE_ACTION =
            ThreadLocal.withInitial(() -> 0);
    private static final ThreadLocal<Integer> IN_FREEFORM_BYPASS =
            ThreadLocal.withInitial(() -> 0);
    private static final ThreadLocal<Integer> IN_GFRC_OBSERVER =
            ThreadLocal.withInitial(() -> 0);
    @Override
    public void install(HookSession session) {
        installFixedScreenStateGuard(session);

        boolean globalBlacklistBypass = session.config().getBoolean(
                "game_safe_feature_gate", false);
        boolean shoulderEnabled = session.config().getBoolean(
                "game_shoulder_key_enabled", false)
                || session.config().getBoolean("game_assist_shoulder_enabled", false);
        boolean comboEnabled = session.config().getBoolean(
                "game_space_combo_speed_enabled", false);
        boolean vibrationUnlimited = session.config().getBoolean(
                "game_4d_vibration_unlimited_apps", false);
        boolean superResolutionUnlimited = session.config().gameSuperResolutionUnlimitedApps();
        boolean suppressSuperResolutionToasts = session.config().getBoolean(
                "game_super_resolution_suppress_toasts", false);
        boolean forceOverlay = session.config().getBoolean("game_force_overlay_capability", false);
        boolean voiceUnfreeze = session.config().getBoolean("game_magic_voice_unfreeze", false);
        boolean soundUnfreeze = session.config().getBoolean("game_space_sound_effects_unfreeze", false);
        boolean audioEqualizerAllGames = session.config().gameAudioEqualizerAllGames();
        boolean freeformUnfreeze = session.config().getBoolean(
                "game_allow_third_party_freeform", false);
        boolean safeFeatureGate = globalBlacklistBypass || shoulderEnabled || comboEnabled
                || superResolutionUnlimited || vibrationUnlimited || forceOverlay
                || voiceUnfreeze || soundUnfreeze || audioEqualizerAllGames
                || freeformUnfreeze || suppressSuperResolutionToasts;
        if (!safeFeatureGate) {
            session.log("GAME_FEATURES_DISABLED");
            return;
        }

        SuperResolutionToastPolicy.install(session, suppressSuperResolutionToasts);

        // RedMagicOS stores the final per-game deny/allow lists in Settings.Global
        // and consults them after the Java capability checks.
        session.hook(Settings.Global.class, "getString", chain -> {
            Object key = HookValues.arg(chain, 1);
            if (key instanceof String) {
                String strKey = (String) key;
                if (isSafeBlacklistKey(strKey, shoulderEnabled, comboEnabled,
                        superResolutionUnlimited, vibrationUnlimited,
                        audioEqualizerAllGames, globalBlacklistBypass)) {
                    session.log("GAME_ASSIST_GLOBAL_BLACKLIST_BYPASSED key=" + key);
                    return "";
                }
            }
            return chain.proceed();
        }, android.content.ContentResolver.class, String.class);

        Class<?> rangeLineTile = session.findOptionalClass(
                "cn.nubia.gameassist.plugin.tiles.RangeLineTile");
        if (rangeLineTile != null && shoulderEnabled) {
            // Handle clicking RangeLineTile: toggle off or open line configuration and enable
            session.hook(rangeLineTile, "S", chain -> {
                Object owner = chain.getThisObject();
                HookValues.writeField(owner, Boolean.TRUE, "r", "mIsGameScene");
                Object pkg = HookValues.readField(owner, "s", "mCurPackage");
                if (pkg == null || "".equals(pkg)) {
                    try {
                        Class<?> systemMgr = session.findOptionalClass("com.zte.gameassist.common.SystemMgr");
                        if (systemMgr != null) {
                            pkg = systemMgr.getMethod("t").invoke(null);
                            if (pkg != null) {
                                HookValues.writeField(owner, pkg, "s", "mCurPackage");
                            }
                        }
                    } catch (Throwable ignored) {}
                }

                Boolean enabled = (Boolean) HookValues.readField(owner, "t", "mEnabled");
                if (enabled == null) enabled = false;

                if (enabled) {
                    HookValues.invoke(owner, "B0", 0);
                    HookValues.writeField(owner, Boolean.FALSE, "t", "mEnabled");
                    session.log("GAME_ASSIST_RANGE_LINE_TOGGLED_OFF");
                } else {
                    boolean firstClick = true;
                    Object contextObj = HookValues.readField(owner, "i", "mContext");
                    try {
                        Class<?> spUtil = session.findOptionalClass("com.zte.gameassist.utils.SharedPreferencesUtil");
                        if (spUtil != null && contextObj instanceof Context) {
                            Object instance = spUtil.getMethod("k", Context.class).invoke(null, contextObj);
                            if (instance != null) {
                                firstClick = (Boolean) spUtil.getMethod("n", String.class).invoke(instance, String.valueOf(pkg));
                                if (firstClick) {
                                    spUtil.getMethod("W", String.class).invoke(instance, String.valueOf(pkg));
                                }
                            }
                        }
                    } catch (Throwable ignored) {}

                    if (firstClick) {
                        HookValues.invokeNoArg(owner, "C0");
                    } else {
                        Object hostObj = HookValues.readField(owner, "h", "mHost");
                        if (hostObj != null) {
                            HookValues.invokeNoArg(hostObj, "b");
                        }
                        HookValues.invoke(owner, "B0", 1);
                    }
                    HookValues.writeField(owner, Boolean.TRUE, "t", "mEnabled");
                    session.log("GAME_ASSIST_RANGE_LINE_ENABLED pkg=" + pkg + " firstClick=" + firstClick);
                }
                HookValues.invokeNoArg(owner, "p0");
                return Boolean.TRUE;
            });

            // When clicking settings / gear on RangeLineTile, ALWAYS open line settings
            session.hook(rangeLineTile, "a0", chain -> {
                Object owner = chain.getThisObject();
                HookValues.invokeNoArg(owner, "C0");
                return Boolean.TRUE;
            });

            // When C0() is called (opening the line UI), ensure the intent carries packagename & packageName.
            session.hook(rangeLineTile, "C0", chain -> {
                Object owner = chain.getThisObject();
                Object pkg = HookValues.readField(owner, "s", "mCurPackage");
                Object contextObj = HookValues.readField(owner, "i", "mContext");
                if (pkg == null || "".equals(pkg)) {
                    try {
                        Class<?> systemMgr = session.findOptionalClass("com.zte.gameassist.common.SystemMgr");
                        if (systemMgr != null) {
                            pkg = systemMgr.getMethod("t").invoke(null);
                        }
                    } catch (Throwable ignored) {}
                }
                if ((pkg == null || "".equals(pkg)) && contextObj instanceof Context) {
                    try {
                        pkg = Settings.Global.getString(((Context) contextObj).getContentResolver(), "nubia_redmagic_game_type");
                        if (pkg == null || "".equals(pkg)) {
                            pkg = Settings.Global.getString(((Context) contextObj).getContentResolver(), "performance_mode_package");
                        }
                    } catch (Throwable ignored) {}
                }
                if (pkg == null || "".equals(pkg)) {
                    pkg = "com.tencent.tmgp.sgame";
                }
                HookValues.writeField(owner, pkg, "s", "mCurPackage");
                Object hostObj = HookValues.readField(owner, "h", "mHost");
                if (hostObj != null) {
                    HookValues.invokeNoArg(hostObj, "b");
                }
                if (contextObj instanceof Context) {
                    android.content.Intent intent = new android.content.Intent("cn.nubia.gamehelperline.ACTION_OPEN_LINE_MAIN_VIEW");
                    intent.setPackage("cn.nubia.gamehelperline");
                    intent.putExtra("packagename", (String) pkg);
                    intent.putExtra("packageName", (String) pkg);
                    try {
                        ((Context) contextObj).startForegroundService(intent);
                    } catch (Throwable t) {
                        try {
                            ((Context) contextObj).startService(intent);
                        } catch (Throwable ignored) {}
                    }
                    android.content.Intent bIntent = new android.content.Intent("cn.nubia.gamelauncher.action.START_RANGELINE");
                    bIntent.setPackage("cn.nubia.gamehelperline");
                    bIntent.putExtra("packagename", (String) pkg);
                    bIntent.putExtra("packageName", (String) pkg);
                    bIntent.putExtra("enable", 1);
                    ((Context) contextObj).sendBroadcast(bIntent);
                    session.log("GAME_ASSIST_RANGE_LINE_C0_DISPATCHED pkg=" + pkg);
                    return null;
                }
                return chain.proceed();
            });

            // When B0(int) is called, ensure intent carries packageName & packagename
            session.hook(rangeLineTile, "B0", chain -> {
                Object owner = chain.getThisObject();
                Object pkg = HookValues.readField(owner, "s", "mCurPackage");
                if (pkg == null || "".equals(pkg)) {
                    try {
                        Class<?> systemMgr = session.findOptionalClass("com.zte.gameassist.common.SystemMgr");
                        if (systemMgr != null) {
                            pkg = systemMgr.getMethod("t").invoke(null);
                            if (pkg != null) {
                                HookValues.writeField(owner, pkg, "s", "mCurPackage");
                            }
                        }
                    } catch (Throwable ignored) {}
                }
                int enable = (Integer) HookValues.arg(chain, 0);
                Object contextObj = HookValues.readField(owner, "i", "mContext");
                if (contextObj instanceof Context) {
                    android.content.Intent intent = new android.content.Intent("cn.nubia.gamelauncher.action.START_RANGELINE");
                    intent.setPackage("cn.nubia.gamehelperline");
                    if (pkg instanceof String && !((String) pkg).isEmpty()) {
                        intent.putExtra("packagename", (String) pkg);
                        intent.putExtra("packageName", (String) pkg);
                    }
                    intent.putExtra("enable", enable);
                    ((Context) contextObj).sendBroadcast(intent);
                    session.log("GAME_ASSIST_RANGE_LINE_B0_SENT enable=" + enable + " pkg=" + pkg);
                    return null;
                }
                return chain.proceed();
            }, int.class);
            session.log("GAME_ASSIST_RANGE_LINE_TILE_HOOKED");
        }

        Class<?> rotationMgr = session.findOptionalClass("com.zte.gameassist.common.RotationMgr");
        if (rotationMgr != null) {
            session.hook(rotationMgr, "j", chain -> Boolean.TRUE);
            session.log("GAME_ASSIST_ROTATION_CHECK_BYPASSED");
        }

        Class<?> qsTile = session.findOptionalClass("cn.nubia.gameassist.common.QSTile");
        if (qsTile != null) {
            // SuperResolutionTile, SoundEffectTile, and RangeLineTile all call
            // super.S() / super.a0() / super.c0() first, which overwrites r (mIsGameScene)
            // and s (mCurPackage) from SystemMgr. Repair r/s immediately after super runs
            // so subclass checks see valid game-scene state even for non-GameSpace apps.
            session.hook(qsTile, "S", chain -> {
                Object res = chain.proceed();
                Object owner = chain.getThisObject();
                HookValues.writeField(owner, Boolean.TRUE, "r", "mIsGameScene");
                if (shouldForceTileGameContext(owner, shoulderEnabled,
                        superResolutionUnlimited, audioEqualizerAllGames)) {
                    ensureTilePackage(session, owner);
                }
                return res;
            });
            session.hook(qsTile, "a0", chain -> {
                Object res = chain.proceed();
                Object owner = chain.getThisObject();
                if (shouldForceTileGameContext(owner, shoulderEnabled,
                        superResolutionUnlimited, audioEqualizerAllGames)) {
                    HookValues.writeField(owner, Boolean.TRUE, "r", "mIsGameScene");
                    ensureTilePackage(session, owner);
                }
                return res;
            });
            Class<?> qsState = session.findOptionalClass("cn.nubia.gameassist.common.QSTile$State");
            if (qsState != null) {
                session.hookStructural(qsTile, new String[]{"c0"},
                        void.class, Boolean.FALSE, chain -> {
                            Object res = chain.proceed();
                            Object owner = chain.getThisObject();
                            if (shouldForceTileGameContext(owner, shoulderEnabled,
                                    superResolutionUnlimited, audioEqualizerAllGames)) {
                                HookValues.writeField(owner, Boolean.TRUE, "r", "mIsGameScene");
                                ensureTilePackage(session, owner);
                            }
                            return res;
                        }, qsState, Object.class);
            }
        }

        if (audioEqualizerAllGames) {
            Class<?> soundEffectTile = session.findOptionalClass(
                    "cn.nubia.gameassist.plugin.tiles.SoundEffectTile");
            if (soundEffectTile != null) {
                session.hook(soundEffectTile, "a0", chain -> {
                    int depth = IN_FREEFORM_BYPASS.get();
                    IN_FREEFORM_BYPASS.set(depth + 1);
                    try {
                        return chain.proceed();
                    } finally {
                        IN_FREEFORM_BYPASS.set(depth);
                    }
                });
                session.log("GAME_ASSIST_AUDIO_EQUALIZER_TILE_HOOKED");
            }
        }

        if (superResolutionUnlimited) {
            installSuperResolutionHooks(session);
        }

        // Utils.k() builds the source tile list and calls the private
        // Utils.d(ArrayList) capability filter runs before PluginConfig.g().
        // Restore only entries enabled by this module after the OEM filter;
        // leave all other OEM tiles untouched.
        Class<?> utils = session.findOptionalClass(
                "cn.nubia.gameassist.utils.Utils");
        if (utils != null) {
            session.hookStructural(utils, new String[]{"d"},
                    ArrayList.class, Boolean.TRUE, chain -> {
                        Object result = chain.proceed();
                        if (!(result instanceof List)) {
                            return result;
                        }
                        ArrayList<Object> entries = new ArrayList<>((List<?>) result);
                        addFeatureEntry(entries, "range_line", shoulderEnabled);
                        addFeatureEntry(entries, "operation_devices", shoulderEnabled);
                        addFeatureEntry(entries, "keylink", comboEnabled);
                        addFeatureEntry(entries, "vibrate", vibrationUnlimited);
                        addFeatureEntry(entries, "super_resolution", superResolutionUnlimited);
                        addFeatureEntry(entries, "sound_effect", audioEqualizerAllGames);
                        return entries;
                    }, ArrayList.class);
            if (audioEqualizerAllGames) {
                // Utils.F() is isHideSound(), which checks AudioManager.isDtsESupportedForUid(uid)
                // via Utils.B(Context, int) and hides "sound_effect" for games not on a DTS deep-buffer track.
                session.hook(utils, "F", chain -> Boolean.FALSE);
                session.hookStructural(utils, new String[]{"B"},
                        Boolean.class, Boolean.TRUE, chain -> Boolean.TRUE,
                        Context.class, int.class);
                session.log("GAME_ASSIST_AUDIO_EQUALIZER_DTS_GATE_BYPASSED");
            }
            if (shoulderEnabled) {
                // On RedMagicOS 11.0.18MR1 (GameAssist 16.5), the hide-key package
                // blacklist moved from Utils.L(String) into SubViewController.W(String)
                // (with hardcoded list w containing 王者荣耀/国际服/火影忍者).
                Class<?> subViewController = session.findOptionalClass(
                        "cn.nubia.gameassist.operation.SubViewController");
                if (subViewController != null) {
                    session.hookStructural(subViewController, new String[]{"W"},
                            boolean.class, Boolean.FALSE, chain -> {
                                Object packageName = HookValues.arg(chain, 0);
                                if (globalBlacklistBypass || isKingOfGloryPackage(packageName)
                                        || "com.tencent.KiHan".equals(packageName)) {
                                    session.log("GAME_ASSIST_SHOULDER_ENTRY_BLACKLIST_BYPASSED package="
                                            + packageName);
                                    return Boolean.FALSE;
                                }
                                return chain.proceed();
                            }, String.class);
                }
                // Keep legacy Utils.L(String) fallback only when the build actually
                // exposes a boolean(String) overload (in 16.5 Utils.L became boolean(Context)).
                List<Method> legacyHideKey = session.findMethods(utils, "L", String.class);
                for (Method m : legacyHideKey) {
                    if (m.getReturnType() == boolean.class) {
                        session.hook(m, chain -> {
                            Object packageName = HookValues.arg(chain, 0);
                            if (isKingOfGloryPackage(packageName)) {
                                session.log("GAME_ASSIST_SHOULDER_ENTRY_BLACKLIST_BYPASSED package="
                                        + packageName);
                                return Boolean.FALSE;
                            }
                            return chain.proceed();
                        });
                    }
                }
                session.log("GAME_ASSIST_SHOULDER_ENTRY_VISIBILITY_REPAIRED");
            }
            if (forceOverlay) {
                // Utils.c(Context) calls checkFloatingWindowPermission via ContentProvider
                // and redirects to the permission prompt when false.
                Method checkFloatPerm = session.findStructuralMethod(
                        utils, new String[]{"c"}, boolean.class, Boolean.TRUE, Context.class);
                if (checkFloatPerm != null) {
                    session.hook(checkFloatPerm, chain -> Boolean.TRUE);
                }
            }
            if (superResolutionUnlimited || audioEqualizerAllGames) {
                // isInFreeformMode (hasWindowReply) shifted from Utils.P(Context) to
                // Utils.M(Context) in GameAssist 16.5 (where P(Context) is now a void
                // synthetic version-saver lambda). Require boolean return type explicitly.
                Method freeformCheck = findBooleanContextMethod(utils, "M", "P");
                if (freeformCheck != null) {
                    session.hook(freeformCheck, chain -> {
                        if (IN_SR_TILE_ACTION.get() > 0 || IN_FREEFORM_BYPASS.get() > 0) {
                            return Boolean.FALSE;
                        }
                        return chain.proceed();
                    });
                }
            }
            session.log("GAME_ASSIST_TILE_CAPABILITY_FILTER_REPAIRED");
        }

        // These are the concrete feature gates used by the tile constructors,
        // labels and the shoulder-key editor.  They are opt-in and scoped to
        // the matching module switch, so disabling a switch restores the OEM
        // result instead of leaving a permanently enabled feature behind.
        Class<?> zteFeature = session.findOptionalClass(
                "com.zte.gameassist.config.ZteFeature");
        if (zteFeature != null) {
            if (shoulderEnabled) {
                session.hook(zteFeature, "isSupportXGravityPlugin",
                        chain -> Boolean.TRUE);
                session.hook(zteFeature, "isSupportPeripheralControl",
                        chain -> Boolean.TRUE);
                session.hook(zteFeature, "isSupportTouchGameKey",
                        chain -> Boolean.TRUE);
                session.log("GAME_ASSIST_SHOULDER_FEATURE_GATES_ENABLED");
            }
            if (comboEnabled) {
                // This method is private in the current GameAssist build;
                // HookSession resolves private declarations as well.
                session.hook(zteFeature, "isSupportOneKeyLink",
                        chain -> Boolean.TRUE);
                session.log("GAME_ASSIST_COMBO_FEATURE_GATE_ENABLED");
            }
            if (superResolutionUnlimited) {
                session.hook(zteFeature, "isSupportSuperResolution",
                        chain -> Boolean.TRUE);
                session.hook(zteFeature, "isSupportSuperResolutionSettings",
                        chain -> Boolean.TRUE);
                session.log("GAME_ASSIST_SUPER_RESOLUTION_FEATURE_GATES_ENABLED");
            }
            if (forceOverlay) {
                for (String name : new String[]{
                        "supportWindowReply",
                        "isSupportMagicWindow",
                        "isSupportFloatWindow",
                        "isSupportAppFloat"
                }) {
                    for (Method m : session.findMethods(zteFeature, name)) {
                        session.hook(m, chain -> Boolean.TRUE);
                    }
                }
                session.log("GAME_ASSIST_FORCE_OVERLAY_FEATURE_GATES_ENABLED");
            }
            if (voiceUnfreeze) {
                session.hook(zteFeature, "isSupportVoiceController", chain -> Boolean.TRUE);
                session.hook(zteFeature, "isSupportGameVoiceAssist", chain -> Boolean.TRUE);
                session.log("GAME_ASSIST_VOICE_FEATURE_GATES_ENABLED");
            }
            if (soundUnfreeze || audioEqualizerAllGames) {
                if (soundUnfreeze) {
                    session.hook(zteFeature, "isSupportSoundProbe", chain -> Boolean.TRUE);
                }
                session.hook(zteFeature, "isSupportAudioEqualizer", chain -> Boolean.TRUE);
                session.log("GAME_ASSIST_SOUND_FEATURE_GATES_ENABLED");
            }
            if (freeformUnfreeze) {
                session.hook(zteFeature, "isSupportHostFreeform", chain -> Boolean.TRUE);
                session.hook(zteFeature, "isSupportChatAssistInPlugin", chain -> Boolean.TRUE);
                session.log("GAME_ASSIST_FREEFORM_FEATURE_GATES_ENABLED");
            }
        }

        if (forceOverlay) {
            session.hook(Settings.class, "canDrawOverlays", chain -> Boolean.TRUE, Context.class);
        }

        Class<?> pluginConfig = session.findClass(
                "cn.nubia.gameassist.plugin.config.PluginConfig");
        // PluginConfig.d/l are the actual policy path used by the tiles.
        // Keep this override in addition to Settings.Global: on some
        // RedMagicOS builds the value is read before the Settings cache
        // is initialized, so the global getter is not reached again.
        session.hook(pluginConfig, "d", chain -> {
            Object feature = HookValues.arg(chain, 1);
            if (globalBlacklistBypass || isSafeFeature(feature, shoulderEnabled, comboEnabled,
                    superResolutionUnlimited, vibrationUnlimited, audioEqualizerAllGames)) {
                session.log("GAME_ASSIST_PLUGIN_BLACKLIST_BYPASSED feature=" + feature);
                return new String[0];
            }
            return chain.proceed();
        }, Context.class, String.class);
        if (audioEqualizerAllGames) {
            // PluginConfig.i(Context, String) reads game_assist_white_list_<feature>.
            session.hook(pluginConfig, "i", chain -> {
                if ("sound_effect".equals(HookValues.arg(chain, 1))) {
                    return new String[0];
                }
                return chain.proceed();
            }, Context.class, String.class);
        }
        // l() is the capability decision used by g() to build the floating
        // panel tile list. It is separate from f0(), which represents the
        // current package's tile state. Preserve explicit OEM off switches.
        session.hook(pluginConfig, "l", chain -> {
            Object feature = HookValues.arg(chain, 1);
            if (!isSafeFeature(feature, shoulderEnabled, comboEnabled,
                    superResolutionUnlimited, vibrationUnlimited, audioEqualizerAllGames)) {
                return chain.proceed();
            }
            if ("range_line".equals(feature)) {
                return Boolean.TRUE;
            }
            Object context = HookValues.arg(chain, 0);
            if (context instanceof Context && feature instanceof String
                    && !isPluginEntryEnabled((Context) context, (String) feature)) {
                return Boolean.FALSE;
            }
            return Boolean.TRUE;
        }, Context.class, String.class, String.class);
        // A few builds cache g() before the first l() evaluation. Ensure the
        // requested tile specs are present without changing their on/off
        // state or bypassing an explicit plugin disable switch.
        session.hook(pluginConfig, "g", chain -> {
            Object result = chain.proceed();
            Object context = HookValues.arg(chain, 0);
            if (!(result instanceof List) || !(context instanceof Context)) {
                return result;
            }
            List<Object> entries = new ArrayList<>((List<?>) result);
            addUiEntry(entries, (Context) context, "range_line", shoulderEnabled);
            addUiEntry(entries, (Context) context, "operation_devices", shoulderEnabled);
            addUiEntry(entries, (Context) context, "keylink", comboEnabled);
            addUiEntry(entries, (Context) context, "vibrate", vibrationUnlimited);
            addUiEntry(entries, (Context) context, "super_resolution",
                    superResolutionUnlimited);
            addUiEntry(entries, (Context) context, "sound_effect",
                    audioEqualizerAllGames);
            return entries;
        }, Context.class);
        session.log("GAME_ASSIST_SAFE_ENTRY_HOOKS_INSTALLED");

        if (vibrationUnlimited) {
            Class<?> vibrateTile = session.findOptionalClass(
                    "cn.nubia.gameassist.plugin.tiles.VibrateTile");
            if (vibrateTile != null) {
                // The tile recalculates package support on each game change.
                // Keep the OEM vibration implementation and current toggle
                // state while bypassing only its per-package capability gate.
                session.hook(vibrateTile, "I0", chain -> {
                    HookValues.writeField(chain.getThisObject(), Boolean.TRUE, "x");
                    return Boolean.TRUE;
                });
                session.hook(vibrateTile, "w", chain -> {
                    Object result = chain.proceed();
                    HookValues.writeField(chain.getThisObject(), Boolean.TRUE, "w");
                    return result;
                }, boolean.class, android.net.Uri.class);
                session.log("GAME_ASSIST_4D_VIBRATION_ALL_APPS_ENABLED");
            }
        }
    }

    /**
     * GameAssist registers fold-screen observers before InflaterHelper has
     * published its first FixedScreenState.  ObserverData immediately invokes
     * a newly registered observer, and the stock panel callback dereferences
     * that null value in GameAssistWindowManager.A0().  Skip only that one
     * invalid callback; the normal non-null callback still runs unchanged.
     */
    private static void installFixedScreenStateGuard(HookSession session) {
        Class<?> fixedScreenState = session.findOptionalClass(
                "com.zte.gameassist.common.InflaterHelper$FixedScreenState");
        if (fixedScreenState == null) {
            return;
        }

        AtomicBoolean logged = new AtomicBoolean();
        hookNullFixedScreenStateCallback(session,
                "cn.nubia.gameassist.panel.GameAssistWindowManager", "A0",
                fixedScreenState, logged);
        // These observers use the same OEM state object. They currently guard
        // some null paths themselves, but keeping the callback boundary safe
        // avoids the same regression if a vendor build removes that check.
        hookNullFixedScreenStateCallback(session,
                "cn.nubia.plugin.gameratio.GameRatioIndicatorWindow", "V",
                fixedScreenState, logged);
        hookNullFixedScreenStateCallback(session,
                "com.zte.plugin.reminder.GameReminderWindowManager", "M",
                fixedScreenState, logged);
        session.log("GAME_ASSIST_FIXED_SCREEN_STATE_GUARD_INSTALLED");
    }

    private static void hookNullFixedScreenStateCallback(
            HookSession session,
            String ownerName,
            String methodName,
            Class<?> fixedScreenState,
            AtomicBoolean logged
    ) {
        Class<?> owner = session.findOptionalClass(ownerName);
        if (owner == null) {
            return;
        }
        session.hook(owner, methodName, chain -> {
            if (HookValues.arg(chain, 0) == null) {
                if (logged.compareAndSet(false, true)) {
                    session.log("GAME_ASSIST_NULL_FIXED_SCREEN_STATE_SKIPPED owner="
                            + ownerName);
                }
                return null;
            }
            return chain.proceed();
        }, fixedScreenState);
    }

    private static void addFeatureEntry(
            List<Object> entries, String feature, boolean requested) {
        if (requested && !entries.contains(feature)) {
            entries.add(feature);
        }
    }

    private static void addUiEntry(
            List<Object> entries, Context context, String feature, boolean requested) {
        if (requested && !entries.contains(feature)) {
            if ("range_line".equals(feature) || isPluginEntryEnabled(context, feature)) {
                entries.add(feature);
            }
        }
    }

    private static boolean isPluginEntryEnabled(Context context, String feature) {
        try {
            android.content.ContentResolver resolver = context.getContentResolver();
            return Settings.Global.getInt(resolver,
                    "game_assist_enable_plugin_" + feature, 1) == 1
                    && Settings.Global.getInt(resolver,
                    "game_assist_trigger_space_" + feature, 3) != 0;
        } catch (Throwable ignored) {
            return true;
        }
    }

    private static boolean isKingOfGloryPackage(Object packageName) {
        if (!(packageName instanceof String)) {
            return false;
        }
        String value = (String) packageName;
        return "com.tencent.tmgp.sgame".equals(value)
                || "com.tencent.tmgp.sgamece".equals(value)
                || "com.levelinfinite.sgameGlobal".equals(value)
                || "com.levelinfinite.sgameGlobal.midaspay".equals(value);
    }

    private static Method findBooleanContextMethod(Class<?> type, String... names) {
        if (type == null || names == null) {
            return null;
        }
        for (String name : names) {
            try {
                Method m = type.getDeclaredMethod(name, Context.class);
                if (Modifier.isStatic(m.getModifiers())
                        && m.getReturnType() == boolean.class
                        && !m.isSynthetic()) {
                    return m;
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static boolean isSafeBlacklistKey(
            String key, boolean shoulderEnabled, boolean comboEnabled,
            boolean superResolutionEnabled, boolean vibrationEnabled,
            boolean audioEqualizerAllGames, boolean globalBlacklistBypass) {
        if (globalBlacklistBypass && key.startsWith("game_assist_black_list_")) {
            return true;
        }
        if ("game_assist_black_list_range_line".equals(key)
                || "game_assist_black_list_touch_key".equals(key)) {
            return shoulderEnabled;
        }
        if ("game_assist_black_list_keylink".equals(key)
                || "game_assist_black_list_touch_long_keylink_point".equals(key)) {
            return comboEnabled;
        }
        if (("game_assist_black_list_super_resolution".equals(key)
                || "game_assist_black_list_super_resolution_old".equals(key))
                && superResolutionEnabled) {
            return true;
        }
        if (("game_assist_black_list_sound_effect".equals(key)
                || "game_assist_white_list_sound_effect".equals(key))
                && audioEqualizerAllGames) {
            return true;
        }
        return "game_assist_black_list_vibrate".equals(key) && vibrationEnabled;
    }

    private static boolean isSafeFeature(
            Object feature, boolean shoulderEnabled, boolean comboEnabled,
            boolean superResolutionEnabled, boolean vibrationEnabled,
            boolean audioEqualizerAllGames) {
        if (!(feature instanceof String)) {
            return false;
        }
        String value = (String) feature;
        if ("range_line".equals(value)) {
            return shoulderEnabled;
        }
        if ("keylink".equals(value) || "touch_long_keylink_point".equals(value)) {
            return comboEnabled;
        }
        if ("vibrate".equals(value)) {
            return vibrationEnabled;
        }
        if ("sound_effect".equals(value)) {
            return audioEqualizerAllGames;
        }
        return ("super_resolution".equals(value) || "super_resolution_old".equals(value))
                && superResolutionEnabled;
    }

    /**
     * Deterministic, race-free GFRC super-resolution & frame-rate hooks.
     *
     * Leaves SuperResolutionViewController as the sole writer of Settings.Global.game_gfrc_mode
     * (no competing syncGfrcModeSettings writes), synchronizes SuperResolutionTypeDataManager,
     * prevents f8564m from staying stuck true, binds SystemMgr.v() to the target game package
     * during controller/settings operations, and handles first-open/origin states cleanly.
     */
    private static void installSuperResolutionHooks(HookSession session) {
        try {
            Class<?> sysProp = Class.forName("android.os.SystemProperties");
            Method setMethod = sysProp.getMethod("set", String.class, String.class);
            setMethod.invoke(null, "vendor.gpp.allgame.enable", "1");
        } catch (Throwable ignored) {
        }

        // Prevent GameAssist from wiping game_gfrc_mode to null/empty on game start.
        session.hook(Settings.Global.class, "putString", chain -> {
            Object key = HookValues.arg(chain, 1);
            Object value = HookValues.arg(chain, 2);
            if ("game_gfrc_mode".equals(key) && (value == null || "".equals(value))) {
                session.log("GAME_ASSIST_PREVENT_WIPING_GFRC_MODE");
                return Boolean.FALSE;
            }
            return chain.proceed();
        }, android.content.ContentResolver.class, String.class, String.class);

        // Bind SystemMgr.v() to the explicit target game package while inside GFRC controller
        // or settings-window operations, preventing transient dialogs/overlays from corrupting
        // the package key used to read/write imageQuality & frameRate.
        Class<?> systemMgr = session.findOptionalClass("com.zte.gameassist.common.SystemMgr");
        if (systemMgr != null) {
            session.hook(systemMgr, "v", chain -> {
                String pinned = ACTIVE_SR_PACKAGE.get();
                if (pinned != null && !pinned.isEmpty()) {
                    return pinned;
                }
                Object orig = chain.proceed();
                if (orig instanceof String && !((String) orig).isEmpty()) {
                    return orig;
                }
                Object fallback = invokeStaticNoArg(systemMgr, "t");
                return fallback instanceof String ? fallback : orig;
            });
        }

        // Synchronize SuperResolutionTypeDataManager and normalize null quality/frameRate values
        // to eliminate ConcurrentModificationException (between MainLooper ContentObserver and
        // TileThread) and NPEs when only one of imageQuality/frameRate was saved.
        Class<?> typeDataMgr = session.findOptionalClass(
                "cn.nubia.plugin.superresolution.SuperResolutionTypeDataManager");
        if (typeDataMgr != null) {
            session.hookStructural(typeDataMgr, new String[]{"d"},
                    String.class, Boolean.FALSE, chain -> {
                        Object owner = chain.getThisObject();
                        Object result;
                        synchronized (owner) {
                            result = chain.proceed();
                        }
                        if (result == null) {
                            Object key = HookValues.arg(chain, 1);
                            return "imageQuality".equals(key) ? "origin" : "frameRate_origin";
                        }
                        return result;
                    }, String.class, String.class);
            session.hookStructural(typeDataMgr, new String[]{"h"},
                    void.class, Boolean.FALSE, chain -> {
                        Object owner = chain.getThisObject();
                        synchronized (owner) {
                            return chain.proceed();
                        }
                    }, String.class, String.class, String.class);
            session.hook(typeDataMgr, "g", chain -> {
                Object owner = chain.getThisObject();
                synchronized (owner) {
                    Object res = chain.proceed();
                    Object list = HookValues.readFieldByType(owner, List.class, "a");
                    if (list == null) {
                        HookValues.writeFieldByType(owner, new ArrayList<>(), List.class, "a");
                    }
                    return res;
                }
            });
            session.hook(typeDataMgr, "i", chain -> {
                Object owner = chain.getThisObject();
                synchronized (owner) {
                    return chain.proceed();
                }
            });
        }

        Class<?> superResolution = session.findOptionalClass(
                "cn.nubia.plugin.superresolution.SuperResolutionViewController");
        if (superResolution != null) {
            // 1. E(int): normalize capability to expose all tiers (22) and bind package if empty.
            session.hookStructural(superResolution, new String[]{"E"},
                    void.class, Boolean.FALSE, chain -> {
                        int capability = HookValues.intArg(chain, 0, 0);
                        int expanded = GfrcCapabilityPolicy.forGameAssistController(capability);
                        String fallbackPkg = resolveGamePackage(session);
                        String prev = ACTIVE_SR_PACKAGE.get();
                        if ((prev == null || prev.isEmpty()) && fallbackPkg != null) {
                            ACTIVE_SR_PACKAGE.set(fallbackPkg);
                        }
                        try {
                            if (expanded == capability) {
                                return chain.proceed();
                            }
                            return HookValues.proceedWithArgument(chain, 0, expanded);
                        } finally {
                            ACTIVE_SR_PACKAGE.set(prev);
                        }
                    }, int.class);

            // 2. D(String): ContentObserver parser; always reset boolean guard field m in finally
            // so a transient exception can never freeze G() for the rest of the process lifetime.
            session.hook(superResolution, "D", chain -> {
                Object owner = chain.getThisObject();
                int depth = IN_GFRC_OBSERVER.get();
                IN_GFRC_OBSERVER.set(depth + 1);
                try {
                    return chain.proceed();
                } finally {
                    IN_GFRC_OBSERVER.set(depth);
                    if (depth == 0) {
                        HookValues.writeFieldByType(owner, Boolean.FALSE, boolean.class, "m");
                    }
                }
            }, String.class);

            // 3. G(String, String): settings writer; keep j=2, k=2, ensure persisted data is
            // loaded, clear stale observer guard m when invoked outside ContentObserver, and
            // pin SystemMgr.v() to arg0 (target pkg).
            session.hookStructural(superResolution, new String[]{"G"},
                    void.class, Boolean.FALSE, chain -> {
                        Object owner = chain.getThisObject();
                        setControllerCapFields(owner, 2, 2);
                        ensureTypeDataLoaded(session);
                        if (IN_GFRC_OBSERVER.get() == 0) {
                            HookValues.writeFieldByType(owner, Boolean.FALSE, boolean.class, "m");
                        }
                        String pkg = HookValues.stringArg(chain, 0);
                        return runWithPinnedPackage(pkg, chain::proceed);
                    }, String.class, String.class);

            // 4. x(String, String): switch-digit parser; treat 1 and 6 (TGPA) as ON,
            // but keep 0 and 8 (thermal shutoff) as OFF so we do not fight Cube in a loop.
            session.hookStructural(superResolution, new String[]{"x"},
                    boolean.class, Boolean.FALSE, chain -> {
                        Object value = HookValues.arg(chain, 1);
                        return "1".equals(value) || "6".equals(value);
                    }, String.class, String.class);

            // 5. u(int): eco/balance performance-mode auto-disable check -> always false.
            session.hookStructural(superResolution, new String[]{"u"},
                    boolean.class, Boolean.TRUE, chain -> Boolean.FALSE, int.class);

            // 6. B(String): toggle-ON entry; if both imageQuality & frameRate are still origin
            // (w() == true), open the settings window I(pkg) instead of letting K(pkg, true)
            // silently drop the enable request.
            session.hook(superResolution, "B", chain -> {
                Object owner = chain.getThisObject();
                String pkg = HookValues.stringArg(chain, 0);
                ensureTypeDataLoaded(session);
                return runWithPinnedPackage(pkg, () -> {
                    boolean firstOpen = Boolean.TRUE.equals(HookValues.invoke(owner, "v", pkg));
                    boolean bothOrigin = HookValues.invokeBoolean(owner, "w");
                    if (firstOpen || bothOrigin) {
                        HookValues.invoke(owner, "I", pkg);
                        return null;
                    }
                    return chain.proceed();
                });
            }, String.class);

            // 7. F(String): first-open tracker -> pin target package so w() checks the right pkg.
            session.hook(superResolution, "F", chain -> {
                String pkg = HookValues.stringArg(chain, 0);
                return runWithPinnedPackage(pkg, chain::proceed);
            }, String.class);

            // 8. K(String, boolean): enable/disable apply -> block only explicit PerformanceMode
            // or onGameStart auto-disable (never single-letter stack checks), and pin package.
            session.hookStructural(superResolution, new String[]{"K"},
                    void.class, Boolean.FALSE, chain -> {
                        String pkg = HookValues.stringArg(chain, 0);
                        Object enableObj = HookValues.arg(chain, 1);
                        if (Boolean.FALSE.equals(enableObj)
                                && (HookValues.stackContains("PerformanceMode")
                                || HookValues.stackContainsMethod("onGameStart"))) {
                            session.log("GAME_ASSIST_SUPER_RESOLUTION_AUTO_DISABLE_BLOCKED");
                            return null;
                        }
                        ensureTypeDataLoaded(session);
                        return runWithPinnedPackage(pkg, chain::proceed);
                    }, String.class, boolean.class);

            // 9. onGameStart / onGameUpdate: ensure SystemMgr.v() resolves cleanly on game switches.
            session.hook(superResolution, "onGameStart", chain -> {
                String pkg = resolveGamePackage(session);
                return runWithPinnedPackage(pkg, chain::proceed);
            });
            if (!session.findMethods(superResolution, "onGameUpdate").isEmpty()) {
                session.hook(superResolution, "onGameUpdate", chain -> {
                    Object res = chain.proceed();
                    String pkg = resolveGamePackage(session);
                    runWithPinnedPackage(pkg, () -> {
                        HookValues.invokeNoArg(chain.getThisObject(), "onGameStart");
                        return null;
                    });
                    return res;
                });
            }
        }

        // Bind target package in SuperResolutionSettingWindowManager.v(String) & r(View)
        // so selecting quality/frameRate always reads and writes the exact target game package.
        Class<?> settingWindowMgr = session.findOptionalClass(
                "cn.nubia.plugin.superresolution.SuperResolutionSettingWindowManager");
        if (settingWindowMgr != null) {
            session.hook(settingWindowMgr, "v", chain -> {
                String pkg = HookValues.stringArg(chain, 0);
                ensureTypeDataLoaded(session);
                return runWithPinnedPackage(pkg, chain::proceed);
            }, String.class);
            session.hookStructural(settingWindowMgr, new String[]{"r"},
                    void.class, Boolean.FALSE, chain -> {
                        Object pkgObj = HookValues.readField(chain.getThisObject(), "o");
                        String pkg = pkgObj instanceof String ? (String) pkgObj : null;
                        return runWithPinnedPackage(pkg, chain::proceed);
                    }, View.class);
        }

        Class<?> trigger = session.findOptionalClass(
                "com.zte.performance.mindsync.MindSyncManager$Trigger");
        if (trigger != null) {
            session.hook(trigger, "getGfrcCapByPkg", chain -> {
                Object original = chain.proceed();
                int capability = original instanceof Integer ? (Integer) original : 0;
                return GfrcCapabilityPolicy.includeUltraModes(capability);
            }, String.class);
        }

        Class<?> pluginUtils = session.findOptionalClass(
                "cn.nubia.gameassist.plugin.PluginUtils");
        if (pluginUtils != null) {
            session.hookStructural(pluginUtils, new String[]{"e"},
                    int.class, Boolean.FALSE, chain -> {
                        Object original = chain.proceed();
                        int capability = original instanceof Integer ? (Integer) original : 0;
                        return GfrcCapabilityPolicy.includeUltraModes(capability);
                    }, String.class);
            session.hookStructural(pluginUtils, new String[]{"d"},
                    void.class, Boolean.FALSE, chain -> {
                        Object cap = HookValues.arg(chain, 1);
                        if (cap instanceof Integer && ((Integer) cap) == 0) {
                            return null;
                        }
                        return chain.proceed();
                    }, String.class, int.class);
            session.hookStructural(pluginUtils, new String[]{"p"},
                    boolean.class, Boolean.FALSE, chain -> Boolean.TRUE, String.class);
        }

        hookSuperResolutionTileActions(session,
                "cn.nubia.gameassist.plugin.tiles.SuperResolutionTile");
        hookSuperResolutionTileActions(session,
                "cn.nubia.gameassist.plugin.tiles.SuperResolutionOldTile");

        // Bypass low_power and performance-mode gates strictly during SuperResolutionTile
        // S() / a0() / l0() actions via ThreadLocal (no fragile stack-trace checks).
        session.hook(Settings.Global.class, "getInt", chain -> {
            if (IN_SR_TILE_ACTION.get() > 0 && "low_power".equals(HookValues.arg(chain, 1))) {
                return 0;
            }
            return chain.proceed();
        }, android.content.ContentResolver.class, String.class, int.class);

        Class<?> performance = session.findOptionalClass(
                "cn.nubia.gameassist.performance.PerformanceModeController");
        if (performance != null) {
            session.hook(performance, "getPerformanceMode", chain -> {
                if (IN_SR_TILE_ACTION.get() > 0 && HookValues.arg(chain, 0) instanceof String) {
                    return 3;
                }
                return chain.proceed();
            }, String.class);
        }
        session.log("GAME_SUPER_RESOLUTION_ALL_APPS_ENABLED");
    }

    private static void hookSuperResolutionTileActions(HookSession session, String className) {
        Class<?> tileClass = session.findOptionalClass(className);
        if (tileClass == null) {
            return;
        }
        HookSession.HookCallback wrapAction = chain -> {
            int depth = IN_SR_TILE_ACTION.get();
            IN_SR_TILE_ACTION.set(depth + 1);
            try {
                return chain.proceed();
            } finally {
                IN_SR_TILE_ACTION.set(depth);
            }
        };
        session.hook(tileClass, "S", wrapAction);
        session.hook(tileClass, "a0", wrapAction);
        if (!session.findMethods(tileClass, "l0").isEmpty()) {
            session.hook(tileClass, "l0", wrapAction);
        }
    }

    @FunctionalInterface
    private interface ThrowingSupplier {
        Object get() throws Throwable;
    }

    private static Object runWithPinnedPackage(String pkg, ThrowingSupplier action) throws Throwable {
        if (pkg == null || pkg.isEmpty()) {
            return action.get();
        }
        String previous = ACTIVE_SR_PACKAGE.get();
        ACTIVE_SR_PACKAGE.set(pkg);
        try {
            return action.get();
        } finally {
            ACTIVE_SR_PACKAGE.set(previous);
        }
    }

    private static boolean shouldForceTileGameContext(
            Object owner,
            boolean shoulderEnabled,
            boolean superResolutionUnlimited,
            boolean audioEqualizerAllGames
    ) {
        if (owner == null) {
            return false;
        }
        String name = owner.getClass().getName();
        if (superResolutionUnlimited
                && (name.endsWith(".SuperResolutionTile") || name.endsWith(".SuperResolutionOldTile"))) {
            return true;
        }
        if (audioEqualizerAllGames && name.endsWith(".SoundEffectTile")) {
            return true;
        }
        return shoulderEnabled && name.endsWith(".RangeLineTile");
    }

    private static void ensureTilePackage(HookSession session, Object owner) {
        Object pkg = HookValues.readField(owner, "s", "mCurPackage");
        if (pkg instanceof String && !((String) pkg).isEmpty()) {
            return;
        }
        String resolved = resolveGamePackage(session);
        if (resolved == null || resolved.isEmpty()) {
            Object ctxObj = HookValues.readField(owner, "i", "mContext");
            if (ctxObj instanceof Context) {
                try {
                    resolved = Settings.Global.getString(
                            ((Context) ctxObj).getContentResolver(), "nubia_redmagic_game_type");
                    if (resolved == null || resolved.isEmpty()) {
                        resolved = Settings.Global.getString(
                                ((Context) ctxObj).getContentResolver(), "performance_mode_package");
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        if (resolved != null && !resolved.isEmpty()) {
            HookValues.writeField(owner, resolved, "s", "mCurPackage");
        }
    }

    private static Object invokeStaticNoArg(Class<?> type, String... names) {
        Method method = HookValues.findNoArgMethod(type, names);
        if (method == null) {
            return null;
        }
        try {
            return method.invoke(null);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String resolveGamePackage(HookSession session) {
        Class<?> systemMgr = session.findOptionalClass("com.zte.gameassist.common.SystemMgr");
        if (systemMgr == null) {
            return null;
        }
        try {
            Object pkg = systemMgr.getMethod("t").invoke(null);
            if (pkg instanceof String && !((String) pkg).isEmpty()
                    && !"cn.nubia.gameassist".equals(pkg)) {
                return (String) pkg;
            }
        } catch (Throwable ignored) {
        }
        try {
            Object pkg = systemMgr.getMethod("v").invoke(null);
            if (pkg instanceof String && !((String) pkg).isEmpty()
                    && !"cn.nubia.gameassist".equals(pkg)) {
                return (String) pkg;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static void ensureTypeDataLoaded(HookSession session) {
        Class<?> typeDataMgr = session.findOptionalClass(
                "cn.nubia.plugin.superresolution.SuperResolutionTypeDataManager");
        if (typeDataMgr == null) {
            return;
        }
        try {
            Method getInstance = session.findStructuralMethod(
                    typeDataMgr, new String[]{"c"}, typeDataMgr, Boolean.TRUE);
            Object instance = getInstance == null ? null : getInstance.invoke(null);
            if (instance == null) {
                return;
            }
            synchronized (instance) {
                Object list = HookValues.readFieldByType(instance, List.class, "a");
                if (!(list instanceof List) || ((List<?>) list).isEmpty()) {
                    HookValues.invokeNoArg(instance, "g");
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static void setControllerCapFields(Object controller, int imageCap, int frameCap) {
        if (controller == null) {
            return;
        }
        boolean wroteJ = HookValues.writeField(controller, imageCap, "j");
        boolean wroteK = HookValues.writeField(controller, frameCap, "k");
        if (wroteJ && wroteK) {
            return;
        }
        // Structural fallback: set all non-static int fields on SuperResolutionViewController.
        try {
            int idx = 0;
            for (Field f : controller.getClass().getDeclaredFields()) {
                if (!Modifier.isStatic(f.getModifiers()) && f.getType() == int.class) {
                    f.setAccessible(true);
                    f.setInt(controller, idx == 0 ? imageCap : frameCap);
                    idx++;
                }
            }
        } catch (Throwable ignored) {
        }
    }
}
