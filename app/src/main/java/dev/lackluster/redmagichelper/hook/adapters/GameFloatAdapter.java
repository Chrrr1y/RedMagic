package dev.lackluster.redmagichelper.hook.adapters;

import android.content.Context;
import android.content.Intent;

import java.lang.reflect.Field;
import java.util.List;

import dev.lackluster.redmagichelper.hook.HostAdapter;
import dev.lackluster.redmagichelper.hook.HookSession;

/** Floating game-panel boolean capability and equalizer backend adapter. */
public final class GameFloatAdapter implements HostAdapter {
    @Override
    public void install(HookSession session) {
        boolean forceOverlay = session.config().getBoolean("game_force_overlay_capability", false);
        boolean hideChickenDialog = session.config().getBoolean("hide_chicken_mode_dialog", false);
        boolean audioEqualizerAllGames = session.config().gameAudioEqualizerAllGames();
        if (!forceOverlay && !hideChickenDialog && !audioEqualizerAllGames) {
            session.log("GAME_FEATURES_DISABLED");
            return;
        }
        if (hideChickenDialog) {
            Class<?> dialog = session.findClass(
                    "cn.zte.gamefloat.gamekeys.entity.GameChickenModeDialog$ChickenModeDialog");
            session.hook(dialog, "show", chain -> null);
            session.log("GAME_FLOAT_CHICKEN_MODE_DIALOG_HIDDEN");
        }
        if (forceOverlay) {
            Class<?> floatUtil = session.findOptionalClass("cn.zte.gamefloat.utils.FloatWindowUtils");
            if (floatUtil != null) {
                session.hook(floatUtil, "isSupportFloatWindow", chain -> Boolean.TRUE);
                session.hook(floatUtil, "canDrawOverlays", chain -> Boolean.TRUE);
            }
            Class<?> quickHideFloat = session.findOptionalClass(
                    "cn.zte.gamefloat.precisionctl.QuickHideFloatView");
            if (quickHideFloat != null) {
                session.hook(quickHideFloat, "canDrawOverlays", chain -> Boolean.TRUE);
            }
            session.hook(android.provider.Settings.class, "canDrawOverlays",
                    chain -> Boolean.TRUE, Context.class);
            session.log("GAME_FLOAT_FORCE_OVERLAY_CAPABILITY_ENABLED");
        }
        if (audioEqualizerAllGames) {
            installAudioEqualizerSupport(session);
        }
        session.log("GAME_FLOAT_CAPABILITY_SCAN_COMPLETE");
    }

    /**
     * Games launched outside GameSpace or previously excluded from sound_effect may never
     * receive reason=2 (MSG_SEND_EQ_PARAMS) before the user opens the equalizer tile.
     * Ensure default EQ presets are seeded in the local DB on demand so opening and saving
     * EQ parameters works immediately for every game.
     */
    private static void installAudioEqualizerSupport(HookSession session) {
        Class<?> equalizerService = session.findOptionalClass(
                "cn.zte.gamefloat.equalizer.EqualizerService");
        if (equalizerService == null) {
            return;
        }

        session.hook(equalizerService, "onStartCommand", chain -> {
            Object intentObj = HookValues.arg(chain, 0);
            Object result = chain.proceed();
            if (intentObj instanceof Intent) {
                int reason = ((Intent) intentObj).getIntExtra("reason", -1);
                if (reason == 0 || reason == 6) {
                    HookValues.invokeNoArg(chain.getThisObject(), "insertDefaultPlan");
                }
            }
            return result;
        }, Intent.class, int.class, int.class);

        session.hook(equalizerService, "getCurrentEqParamsFromDb", chain -> {
            Object current = chain.proceed();
            if (current != null) {
                return current;
            }
            Object owner = chain.getThisObject();
            if (seedDefaultEqPresetsSync(session, owner)) {
                return chain.proceed();
            }
            return null;
        });
        session.log("GAME_FLOAT_AUDIO_EQUALIZER_ALL_GAMES_ENABLED");
    }

    private static boolean seedDefaultEqPresetsSync(HookSession session, Object service) {
        if (service == null) {
            return false;
        }
        try {
            Object ctxObj = HookValues.readField(service, "mContext");
            Object pkgObj = HookValues.readField(service, "mPackageName");
            Object dataMgr = HookValues.readField(service, "mEqDataManager");
            if (!(ctxObj instanceof Context) || !(pkgObj instanceof String)
                    || ((String) pkgObj).isEmpty() || dataMgr == null) {
                return false;
            }
            Class<?> paramsUtilClass = session.findOptionalClass(
                    "cn.zte.gamefloat.equalizer.util.ParamsValuesUtil");
            if (paramsUtilClass == null) {
                return false;
            }
            Field instanceField = HookValues.findField(paramsUtilClass, "INSTANCE");
            Object paramsUtil = instanceField == null ? null : instanceField.get(null);
            if (paramsUtil == null) {
                return false;
            }
            Object lock = HookValues.readField(service, "lock");
            if (lock == null) {
                lock = service;
            }
            synchronized (lock) {
                Object presets = HookValues.invoke(
                        paramsUtil, "getDefaultPresetValues", ctxObj, pkgObj);
                if (presets instanceof List && !((List<?>) presets).isEmpty()) {
                    HookValues.invoke(dataMgr, "insertDefaultPlanToDB", ctxObj, presets);
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }
}
