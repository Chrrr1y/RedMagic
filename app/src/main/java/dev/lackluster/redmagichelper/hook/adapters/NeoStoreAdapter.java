package dev.lackluster.redmagichelper.hook.adapters;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import dev.lackluster.redmagichelper.hook.HostAdapter;
import dev.lackluster.redmagichelper.hook.HookSession;
import dev.lackluster.redmagichelper.util.HookLog;

/** NeoStore & NeoGameCenter download, splash, and account adaptation. */
public final class NeoStoreAdapter implements HostAdapter {
    @Override
    public void install(HookSession session) {
        boolean gameCenter = "cn.nubia.neogamecenter".equals(session.packageName());
        if (session.config().getBoolean("neostore_download_enabled", false)) {
            installDownloadQueueOptimization(session);
        }

        boolean skipSplash = gameCenter
                ? session.config().neogamecenterSkipSplash()
                : session.config().neostoreSkipSplash();
        if (skipSplash) {
            installSplashBypass(session);
        }

        if (session.config().neostoreAutoSign()) {
            installAutoSign(session, gameCenter);
        }

        if (!gameCenter) {
            if (session.config().neostoreHideMineRecommend()) {
                installHideMineRecommend(session);
            }
            if (session.config().neostoreHideSearchHint()) {
                installHideSearchHint(session);
            }
            if (session.config().neostoreHideSearchDiscover()) {
                installHideSearchDiscover(session);
            }
        }

        if (gameCenter && session.config().neogameLocalSvip()) {
            installLocalSvip(session);
        }

        session.log("NEOSTORE_ADAPTER_INSTALLED package=" + session.packageName());
    }

    private static final class AutoSignState {
        static final String PREFS = "rmh_neostore_auto_sign";
        static final String KEY_SIGNED = "signed_day_user";
        static final long STATUS_COOLDOWN_MS = 10_000L;
        static final int MAX_ATTEMPTS = 3;

        final Handler main = new Handler(Looper.getMainLooper());
        volatile String signedKey;
        volatile String attemptDay;
        volatile boolean signInFlight;
        volatile boolean pendingTaskSign;
        volatile Runnable taskSignFallback;
        volatile long lastStatusReqMs;
        volatile long lastSignStatusSeenMs;
        volatile int attempts;
        volatile int statusErrorRetries;
        volatile Context appContext;
    }

    /**
     * EventBus-driven, once-per-day, version-adaptive auto-sign for both NeoStore
     * (cn.nubia.neostore) and NeoGameCenter (cn.nubia.neogamecenter) using their own
     * BonusPoint endpoints and the "request_sign" tag so UserCenterFragment updates its UI.
     */
    private static void installAutoSign(HookSession session, boolean gameCenter) {
        final AutoSignState state = new AutoSignState();

        Class<?> eventBus = session.findOptionalClass("org.simple.eventbus.EventBus");
        if (eventBus != null) {
            session.hook(eventBus, "post", chain -> {
                Object result = chain.proceed();
                Object event = HookValues.arg(chain, 0);
                Object tagObj = HookValues.arg(chain, 1);
                if (!(tagObj instanceof String)) {
                    return result;
                }
                String tag = (String) tagObj;
                if ("request_get_user_sign".equals(tag)
                        && event != null && !(event instanceof Throwable)) {
                    resetAttemptsIfNewDay(state);
                    state.lastSignStatusSeenMs = System.currentTimeMillis();
                    state.statusErrorRetries = 0;
                    Integer flag = invokeUniqueNoArgInt(event);
                    if (flag != null) {
                        if (flag == 1) {
                            cancelTaskSignFallback(state);
                            state.signInFlight = false;
                            markSignedToday(session, state, gameCenter);
                            HookLog.info(session.packageName(), "NEOSTORE_AUTO_SIGN_ALREADY_DONE");
                        } else if (flag == 0
                                && !state.signInFlight
                                && state.attempts < AutoSignState.MAX_ATTEMPTS
                                && isNeoStoreLoggedIn(session, gameCenter)) {
                            // Server explicitly says not signed today; clear any stale local mark.
                            clearSignedMark(session, state);
                            state.signInFlight = true;
                            state.attempts++;
                            HookLog.info(session.packageName(),
                                    "NEOSTORE_AUTO_SIGN_TRIGGER attempt=" + state.attempts);
                            if (gameCenter) {
                                // NeoGameCenter's recordUserScore takes today's s0.b reward task
                                // from request_get_sign_task so extra voucher rewards are granted.
                                state.pendingTaskSign = true;
                                Runnable fallback = () -> {
                                    if (state.pendingTaskSign) {
                                        state.pendingTaskSign = false;
                                        state.taskSignFallback = null;
                                        invokeRecordSign(session, true, "request_sign", null);
                                    }
                                };
                                state.taskSignFallback = fallback;
                                state.main.postDelayed(fallback, 2_500L);
                                state.main.post(() -> {
                                    if (!invokeGetSignTask(session, true)) {
                                        cancelTaskSignFallback(state);
                                        invokeRecordSign(session, true, "request_sign", null);
                                    }
                                });
                            } else {
                                state.main.post(
                                        () -> invokeRecordSign(session, false, "request_sign", null));
                            }
                        }
                    }
                } else if (gameCenter && "request_get_sign_task".equals(tag)
                        && state.pendingTaskSign) {
                    cancelTaskSignFallback(state);
                    final Object dayTask = (event != null && !(event instanceof Throwable))
                            ? extractGameCenterTodayTask(event)
                            : null;
                    state.main.post(() -> invokeRecordSign(session, true, "request_sign", dayTask));
                } else if ("request_sign".equals(tag) || "request_record_sign".equals(tag)) {
                    resetAttemptsIfNewDay(state);
                    cancelTaskSignFallback(state);
                    state.signInFlight = false;
                    boolean completed = false;
                    if (event != null && !(event instanceof Throwable)) {
                        Integer status = invokeUniqueNoArgInt(event);
                        if (status != null && (status == 0 || status == -1)) {
                            completed = true;
                            markSignedToday(session, state, gameCenter);
                            if (status == 0) {
                                state.main.postDelayed(
                                        () -> invokeGetSignStatus(session, gameCenter), 500L);
                                state.main.postDelayed(
                                        () -> invokeGetUserScore(session, gameCenter), 800L);
                            }
                            HookLog.info(session.packageName(),
                                    "NEOSTORE_AUTO_SIGN_COMPLETED status=" + status);
                        }
                    }
                    if (!completed && !isSignedToday(session, state, gameCenter)
                            && state.attempts < AutoSignState.MAX_ATTEMPTS) {
                        long delay = state.attempts <= 1 ? 5_000L : 15_000L;
                        state.main.postDelayed(
                                () -> requestSignStatusIfNeeded(session, state, gameCenter, true),
                                delay);
                    }
                } else if ("request_check_login".equals(tag)
                        && event != null && !(event instanceof Throwable)) {
                    // AccountMgr.y(...) posts request_check_login BEFORE assigning the logged-in
                    // user and firing w2/s2.f(). Wait briefly, then query only if no sign-status
                    // response arrived from the host's own login bootstrap.
                    resetAttemptsIfNewDay(state);
                    final long loginTs = System.currentTimeMillis();
                    state.main.postDelayed(() -> {
                        if (state.lastSignStatusSeenMs < loginTs) {
                            requestSignStatusIfNeeded(session, state, gameCenter, false);
                        }
                    }, 1500L);
                } else if ("request_check_logout".equals(tag)) {
                    cancelTaskSignFallback(state);
                    state.signedKey = null;
                    state.signInFlight = false;
                    state.attempts = 0;
                    state.statusErrorRetries = 0;
                    state.lastStatusReqMs = 0L;
                }
                return result;
            }, Object.class, String.class);
        } else {
            // Legacy fallback if EventBus class is ever relocated.
            Class<?> callback = session.findOptionalClass(
                    gameCenter ? "n0.s2$d" : "cn.nubia.neostore.model.w2$d");
            if (callback != null) {
                session.hookAny(callback, new String[]{"onSuccess", "b"}, chain -> {
                    Object result = chain.proceed();
                    Object response = HookValues.arg(chain, 0);
                    Integer flag = invokeUniqueNoArgInt(response);
                    if (flag != null && flag == 0
                            && !state.signInFlight
                            && state.attempts < AutoSignState.MAX_ATTEMPTS) {
                        clearSignedMark(session, state);
                        state.signInFlight = true;
                        state.attempts++;
                        state.main.post(
                                () -> invokeRecordSign(session, gameCenter, "request_sign", null));
                    } else if (flag != null && flag == 1) {
                        markSignedToday(session, state, gameCenter);
                    }
                    return result;
                }, Object.class, String.class);
            }
        }

        // w2$d.onError / s2$d.a is empty in OEM builds so a transient network failure during
        // cold-start getUserSign never emits an EventBus message. Retry on error.
        Class<?> signCallback = session.findOptionalClass(
                gameCenter ? "n0.s2$d" : "cn.nubia.neostore.model.w2$d");
        if (signCallback != null) {
            Class<?> appException = session.findOptionalClass(
                    "cn.nubia.neostore.utils.AppException");
            if (appException != null) {
                String[] errorNames = gameCenter ? new String[]{"a", "onError"}
                        : new String[]{"onError", "a"};
                session.hookAny(signCallback, errorNames, chain -> {
                    Object result = chain.proceed();
                    if (!isSignedToday(session, state, gameCenter)
                            && !state.signInFlight
                            && state.statusErrorRetries < 2) {
                        state.statusErrorRetries++;
                        state.main.postDelayed(
                                () -> requestSignStatusIfNeeded(session, state, gameCenter, true),
                                3_000L);
                    }
                    return result;
                }, appException, String.class);
            }
        }

        Class<?> home = session.findOptionalClass("cn.nubia.neostore.ui.main.HomeActivity");
        if (home != null) {
            final Class<?> homeType = home;
            session.hook(home, "onResume", chain -> {
                Object result = chain.proceed();
                Object owner = chain.getThisObject();
                if (homeType.isInstance(owner) && owner instanceof Activity) {
                    state.appContext = ((Activity) owner).getApplicationContext();
                    resetAttemptsIfNewDay(state);
                    if (!isSignedToday(session, state, gameCenter)) {
                        final long resumeTs = System.currentTimeMillis();
                        state.main.postDelayed(() -> {
                            requestSignStatusIfNeeded(session, state, gameCenter, false);
                            // If auto-login has not finished at +800ms, follow up once more.
                            if (!isNeoStoreLoggedIn(session, gameCenter)
                                    && state.lastSignStatusSeenMs < resumeTs) {
                                state.main.postDelayed(
                                        () -> requestSignStatusIfNeeded(
                                                session, state, gameCenter, false),
                                        2_500L);
                            }
                        }, 800L);
                    }
                }
                return result;
            });
        }

        Class<?> userCenter = session.findOptionalClass(
                "cn.nubia.neostore.ui.usercenter.UserCenterFragment");
        if (userCenter != null) {
            HookSession.HookCallback checkOnMineVisible = chain -> {
                Object result = chain.proceed();
                Object owner = chain.getThisObject();
                resetAttemptsIfNewDay(state);
                if (!isSignedToday(session, state, gameCenter)) {
                    state.main.postDelayed(
                            () -> requestSignStatusIfNeeded(session, state, gameCenter, false),
                            400L);
                } else if (isSignButtonStillUnsigned(owner, session.packageName())
                        && isNeoStoreLoggedIn(session, gameCenter)) {
                    state.main.postDelayed(
                            () -> invokeGetSignStatus(session, gameCenter), 200L);
                }
                return result;
            };
            session.hook(userCenter, "onResume", checkOnMineVisible);
            if (!session.findMethods(userCenter, "C0").isEmpty()) {
                session.hook(userCenter, "C0", checkOnMineVisible);
            }
        }

        if (!gameCenter) {
            // HomeActivity.A0() passes key_has_sign=false into DailySignFragment.C0(), which can
            // flash or remain stuck on "签到" if w2.f() completes before DailySignFragment registers
            // its EventBus subscriber. Force key_has_sign=true when already signed today.
            Class<?> dailySign = session.findOptionalClass(
                    "cn.nubia.neostore.ui.usercenter.DailySignFragment");
            Class<?> fragmentManager = session.findOptionalClass(
                    "androidx.fragment.app.FragmentManager");
            if (dailySign != null && fragmentManager != null
                    && !session.findMethods(dailySign, "C0",
                            fragmentManager, boolean.class).isEmpty()) {
                session.hook(dailySign, "C0", chain -> {
                    if (isSignedToday(session, state, false)) {
                        return HookValues.proceedWithArgument(chain, 1, Boolean.TRUE);
                    }
                    return chain.proceed();
                }, fragmentManager, boolean.class);
            }
        }

        Class<?> signActivity = session.findOptionalClass(
                "cn.nubia.neostore.ui.usercenter.SignActivity");
        if (signActivity != null) {
            session.hook(signActivity, "onCreate", chain -> {
                Object result = chain.proceed();
                resetAttemptsIfNewDay(state);
                if (!isSignedToday(session, state, gameCenter)) {
                    state.main.postDelayed(
                            () -> requestSignStatusIfNeeded(session, state, gameCenter, false),
                            600L);
                }
                return result;
            }, Bundle.class);
        }

        session.log("NEOSTORE_AUTO_SIGN_HOOKED package=" + session.packageName());
    }

    private static void cancelTaskSignFallback(AutoSignState state) {
        state.pendingTaskSign = false;
        Runnable r = state.taskSignFallback;
        if (r != null) {
            state.main.removeCallbacks(r);
            state.taskSignFallback = null;
        }
    }

    private static Object extractGameCenterTodayTask(Object signTaskEvent) {
        try {
            Integer dayIdx = invokeUniqueNoArgInt(signTaskEvent);
            Object listObj = HookValues.invokeNoArg(signTaskEvent, "b");
            if (dayIdx != null && listObj instanceof List<?>) {
                List<?> tasks = (List<?>) listObj;
                if (dayIdx >= 0 && dayIdx < tasks.size()) {
                    return tasks.get(dayIdx);
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static boolean isSignButtonStillUnsigned(Object fragment, String packageName) {
        if (fragment == null) {
            return false;
        }
        try {
            Object viewObj = HookValues.invokeNoArg(fragment, "getView");
            if (viewObj instanceof View) {
                View signBtn = HookValues.findView((View) viewObj, packageName, "user_center_sign");
                if (signBtn instanceof TextView) {
                    CharSequence text = ((TextView) signBtn).getText();
                    if (text != null) {
                        String s = text.toString().trim();
                        return "签到".equals(s) || "Sign".equalsIgnoreCase(s);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static void resetAttemptsIfNewDay(AutoSignState state) {
        String today = currentDay();
        if (!today.equals(state.attemptDay)) {
            state.attemptDay = today;
            state.attempts = 0;
            state.statusErrorRetries = 0;
            state.signInFlight = false;
            cancelTaskSignFallback(state);
        }
    }

    private static void requestSignStatusIfNeeded(
            HookSession session,
            AutoSignState state,
            boolean gameCenter,
            boolean ignoreCooldown
    ) {
        resetAttemptsIfNewDay(state);
        if (state.signInFlight || state.attempts >= AutoSignState.MAX_ATTEMPTS) {
            return;
        }
        if (isSignedToday(session, state, gameCenter)
                || !isNeoStoreLoggedIn(session, gameCenter)) {
            return;
        }
        long now = System.currentTimeMillis();
        if (!ignoreCooldown && now - state.lastStatusReqMs < AutoSignState.STATUS_COOLDOWN_MS) {
            return;
        }
        state.lastStatusReqMs = now;
        invokeGetSignStatus(session, gameCenter);
    }

    private static String currentDay() {
        return new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date());
    }

    private static String todayUserKey(HookSession session, boolean gameCenter) {
        int userId = getNeoStoreUserId(session, gameCenter);
        if (userId <= 0) {
            return null;
        }
        return currentDay() + ":" + userId;
    }

    private static Context resolveAppContext(HookSession session, AutoSignState state) {
        Context ctx = state.appContext;
        if (ctx != null) {
            return ctx;
        }
        Class<?> appContextClass = session.findOptionalClass("cn.nubia.neostore.AppContext");
        if (appContextClass != null) {
            Object val = HookValues.invokeStatic(appContextClass, "getContext");
            if (val instanceof Context) {
                state.appContext = ((Context) val).getApplicationContext();
                return state.appContext;
            }
        }
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object app = at.getMethod("currentApplication").invoke(null);
            if (app instanceof Context) {
                state.appContext = ((Context) app).getApplicationContext();
                return state.appContext;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static boolean isSignedToday(
            HookSession session,
            AutoSignState state,
            boolean gameCenter
    ) {
        String key = todayUserKey(session, gameCenter);
        if (key == null) {
            return false;
        }
        if (key.equals(state.signedKey)) {
            return true;
        }
        Context ctx = resolveAppContext(session, state);
        if (ctx != null) {
            try {
                SharedPreferences sp = ctx.getSharedPreferences(
                        AutoSignState.PREFS, Context.MODE_PRIVATE);
                if (key.equals(sp.getString(AutoSignState.KEY_SIGNED, null))) {
                    state.signedKey = key;
                    return true;
                }
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    private static void markSignedToday(
            HookSession session,
            AutoSignState state,
            boolean gameCenter
    ) {
        String key = todayUserKey(session, gameCenter);
        if (key == null) {
            return;
        }
        state.signedKey = key;
        Context ctx = resolveAppContext(session, state);
        if (ctx != null) {
            try {
                ctx.getSharedPreferences(AutoSignState.PREFS, Context.MODE_PRIVATE)
                        .edit()
                        .putString(AutoSignState.KEY_SIGNED, key)
                        .apply();
            } catch (Throwable ignored) {
            }
        }
    }

    private static void clearSignedMark(HookSession session, AutoSignState state) {
        state.signedKey = null;
        Context ctx = resolveAppContext(session, state);
        if (ctx != null) {
            try {
                ctx.getSharedPreferences(AutoSignState.PREFS, Context.MODE_PRIVATE)
                        .edit()
                        .remove(AutoSignState.KEY_SIGNED)
                        .apply();
            } catch (Throwable ignored) {
            }
        }
    }

    private static Object resolveAccountMgr(HookSession session, boolean gameCenter) {
        Class<?> accountClass = gameCenter
                ? session.findOptionalClass("n0.b", "cn.nubia.neostore.model.b")
                : session.findOptionalClass("cn.nubia.neostore.model.b");
        if (accountClass == null) {
            return null;
        }
        try {
            String[] factoryNames = gameCenter ? new String[]{"m", "l"} : new String[]{"l"};
            Method factory = session.findStructuralMethod(
                    accountClass, factoryNames, accountClass, Boolean.TRUE);
            if (factory != null) {
                factory.setAccessible(true);
                return factory.invoke(null);
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static boolean isNeoStoreLoggedIn(HookSession session, boolean gameCenter) {
        Object mgr = resolveAccountMgr(session, gameCenter);
        if (mgr == null) {
            return false;
        }
        try {
            String[] names = gameCenter ? new String[]{"p", "o"} : new String[]{"o"};
            Method loggedIn = session.findStructuralMethod(
                    mgr.getClass(), names, boolean.class, Boolean.FALSE);
            if (loggedIn != null) {
                loggedIn.setAccessible(true);
                return Boolean.TRUE.equals(loggedIn.invoke(mgr));
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static String getNeoStoreTokenId(HookSession session, boolean gameCenter) {
        Object mgr = resolveAccountMgr(session, gameCenter);
        if (mgr == null) {
            return null;
        }
        Object token = gameCenter
                ? HookValues.invokeNoArg(mgr, "q", "p")
                : HookValues.invokeNoArg(mgr, "p");
        return token instanceof String ? (String) token : null;
    }

    private static int getNeoStoreUserId(HookSession session, boolean gameCenter) {
        Object mgr = resolveAccountMgr(session, gameCenter);
        if (mgr == null) {
            return 0;
        }
        Integer uid = gameCenter
                ? HookValues.invokeInt(mgr, "r", "q")
                : HookValues.invokeInt(mgr, "q");
        return uid != null && uid > 0 ? uid : 0;
    }

    private static Object resolveSignModelSingleton(HookSession session, boolean gameCenter) {
        Class<?> model = gameCenter
                ? session.findOptionalClass("n0.s2", "cn.nubia.neostore.model.w2")
                : session.findOptionalClass("cn.nubia.neostore.model.w2");
        if (model == null) {
            return null;
        }
        try {
            Field f = HookValues.findField(model, "n");
            if (f != null && Modifier.isStatic(f.getModifiers())) {
                Object val = f.get(null);
                if (val != null) {
                    return val;
                }
            }
            for (Field field : model.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())
                        && model.isAssignableFrom(field.getType())) {
                    field.setAccessible(true);
                    Object val = field.get(null);
                    if (val != null) {
                        return val;
                    }
                }
            }
            Method values = HookValues.findNoArgMethod(model, "values");
            if (values != null) {
                Object arr = values.invoke(null);
                if (arr instanceof Object[] && ((Object[]) arr).length > 0) {
                    return ((Object[]) arr)[0];
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static Class<?> unwrapSignModelClass(Object instance) {
        Class<?> modelClass = instance.getClass();
        Class<?> sup = modelClass.getSuperclass();
        if (sup != null && sup != Object.class && sup != Enum.class) {
            return sup;
        }
        return modelClass;
    }

    private static Method resolveRecordSignMethod(
            HookSession session,
            Class<?> modelClass,
            boolean gameCenter
    ) {
        if (modelClass == null) {
            return null;
        }
        if (gameCenter) {
            Class<?> taskType = session.findOptionalClass("s0.b");
            if (taskType != null) {
                Method m = session.findStructuralMethod(
                        modelClass, new String[]{"g", "k"}, void.class, Boolean.FALSE,
                        String.class, taskType);
                if (m != null) {
                    return m;
                }
            }
            for (Method m : modelClass.getDeclaredMethods()) {
                if (!Modifier.isStatic(m.getModifiers())
                        && !m.isSynthetic()
                        && !m.isBridge()
                        && m.getReturnType() == void.class
                        && m.getParameterCount() == 2
                        && m.getParameterTypes()[0] == String.class) {
                    return m;
                }
            }
        }
        return session.findStructuralMethod(
                modelClass, new String[]{"g", "k"}, void.class, Boolean.FALSE, String.class);
    }

    private static void invokeGetSignStatus(HookSession session, boolean gameCenter) {
        try {
            Object instance = resolveSignModelSingleton(session, gameCenter);
            if (instance == null) {
                session.missing(gameCenter
                        ? "singleton=n0.s2" : "singleton=cn.nubia.neostore.model.w2");
                return;
            }
            Class<?> modelClass = unwrapSignModelClass(instance);
            Method recordSign = resolveRecordSignMethod(session, modelClass, gameCenter);
            // Version mapping: recordSign "g" -> status "f", recordSign "k" -> status "j" (older).
            String[] candidates = (recordSign != null && "k".equals(recordSign.getName()))
                    ? new String[]{"j", "f"}
                    : new String[]{"f", "j"};
            Method getStatus = HookValues.findNoArgMethod(modelClass, candidates);
            if (getStatus == null) {
                session.missing("method=" + modelClass.getName() + "#f|j()");
                return;
            }
            getStatus.invoke(instance);
            HookLog.info(session.packageName(),
                    "NEOSTORE_AUTO_SIGN_STATUS_REQUESTED method=" + getStatus.getName());
        } catch (Throwable error) {
            session.log("NEOSTORE_AUTO_SIGN_STATUS_FAILED "
                    + error.getClass().getSimpleName());
        }
    }

    private static boolean invokeGetSignTask(HookSession session, boolean gameCenter) {
        try {
            Object instance = resolveSignModelSingleton(session, gameCenter);
            if (instance == null) {
                return false;
            }
            Class<?> modelClass = unwrapSignModelClass(instance);
            Method getTask = HookValues.findNoArgMethod(modelClass, "c");
            if (getTask != null && getTask.getReturnType() == void.class) {
                getTask.invoke(instance);
                HookLog.info(session.packageName(),
                        "NEOSTORE_AUTO_SIGN_TASK_REQUESTED method=" + getTask.getName());
                return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static void invokeRecordSign(
            HookSession session,
            boolean gameCenter,
            String eventTag,
            Object dayTask
    ) {
        try {
            Object instance = resolveSignModelSingleton(session, gameCenter);
            if (instance != null) {
                Class<?> modelClass = unwrapSignModelClass(instance);
                Method sign = resolveRecordSignMethod(session, modelClass, gameCenter);
                if (sign != null) {
                    sign.setAccessible(true);
                    if (sign.getParameterCount() == 2) {
                        sign.invoke(instance, eventTag, dayTask);
                    } else {
                        sign.invoke(instance, eventTag);
                    }
                    HookLog.info(session.packageName(),
                            "NEOSTORE_AUTO_SIGN_REQUESTED method=" + sign.getName()
                                    + " withTask=" + (dayTask != null));
                    return;
                }
            }

            // Universal fallback via unobfuscated BusinessRequestorImp (NeoStore):
            // unique 5-arg method (String token, int actionValue, String softId, String tag, Callback cb)
            if (!gameCenter && invokeRecordSignViaRequestor(session, eventTag)) {
                HookLog.info(session.packageName(),
                        "NEOSTORE_AUTO_SIGN_REQUESTED via=BusinessRequestorImp");
                return;
            }
            session.missing(gameCenter
                    ? "method=n0.s2#g(String,s0.b)"
                    : "method=cn.nubia.neostore.model.w2#g|k(String)");
        } catch (Throwable error) {
            session.log("NEOSTORE_AUTO_SIGN_FAILED " + error.getClass().getSimpleName());
        }
    }

    private static boolean invokeRecordSignViaRequestor(HookSession session, String eventTag) {
        String token = getNeoStoreTokenId(session, false);
        if (token == null || token.isEmpty()) {
            return false;
        }
        Class<?> requestorClass = session.findOptionalClass(
                "cn.nubia.neostore.controler.BusinessRequestorImp");
        if (requestorClass == null) {
            return false;
        }
        try {
            Method factory = session.findUniqueMethod(requestorClass, requestorClass, Boolean.TRUE);
            if (factory == null) {
                return false;
            }
            factory.setAccessible(true);
            Object requestor = factory.invoke(null);
            if (requestor == null) {
                return false;
            }
            Method matched = null;
            int count = 0;
            for (Method m : requestorClass.getDeclaredMethods()) {
                if (Modifier.isStatic(m.getModifiers()) || m.isSynthetic() || m.isBridge()) {
                    continue;
                }
                Class<?>[] p = m.getParameterTypes();
                if (p.length == 5
                        && p[0] == String.class
                        && p[1] == int.class
                        && p[2] == String.class
                        && p[3] == String.class) {
                    matched = m;
                    count++;
                }
            }
            if (count == 1 && matched != null) {
                matched.setAccessible(true);
                matched.invoke(requestor, token, 1, null, eventTag, null);
                return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static void invokeGetUserScore(HookSession session, boolean gameCenter) {
        try {
            Object instance = resolveSignModelSingleton(session, gameCenter);
            if (instance == null) {
                return;
            }
            Class<?> modelClass = unwrapSignModelClass(instance);
            Method recordSign = resolveRecordSignMethod(session, modelClass, gameCenter);
            String[] candidates = (recordSign != null && "k".equals(recordSign.getName()))
                    ? new String[]{"i", "e"}
                    : new String[]{"e", "i"};
            Method getScore = HookValues.findNoArgMethod(modelClass, candidates);
            if (getScore != null) {
                getScore.invoke(instance);
            }
        } catch (Throwable ignored) {
        }
    }

    private static Integer invokeUniqueNoArgInt(Object target) {
        if (target == null) {
            return null;
        }
        Integer direct = HookValues.invokeInt(target, "a");
        if (direct != null) {
            return direct;
        }
        try {
            Method matched = null;
            int count = 0;
            for (Method m : target.getClass().getDeclaredMethods()) {
                if (!Modifier.isStatic(m.getModifiers())
                        && !m.isSynthetic()
                        && m.getParameterCount() == 0
                        && m.getReturnType() == int.class) {
                    matched = m;
                    count++;
                }
            }
            if (count == 1 && matched != null) {
                matched.setAccessible(true);
                Object val = matched.invoke(target);
                if (val instanceof Number) {
                    return ((Number) val).intValue();
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** Hide the "更多推荐" (RecommendAdsView) module in NeoStore's Mine (UserCenterFragment) page. */
    private static void installHideMineRecommend(HookSession session) {
        Class<?> recAdsView = session.findOptionalClass("cn.nubia.neostore.view.RecommendAdsView");
        Class<?> topicEnum = session.findOptionalClass("cn.nubia.neostore.model.e3");
        if (recAdsView != null) {
            Method reqMethod = topicEnum != null
                    ? session.findStructuralMethod(
                            recAdsView, new String[]{"j"}, void.class, Boolean.FALSE, topicEnum)
                    : findSingleEnumArgMethod(recAdsView, "j");
            if (reqMethod != null) {
                session.hook(reqMethod, chain -> {
                    Object topic = HookValues.arg(chain, 0);
                    Object self = chain.getThisObject();
                    boolean isMineRecommend = "USER_CENTER_RECOMMEND_TOPIC".equals(String.valueOf(topic))
                            || "我的页".equals(HookValues.readField(self, "q"));
                    if (isMineRecommend) {
                        if (self instanceof View) {
                            ((View) self).setVisibility(View.GONE);
                        }
                        return null;
                    }
                    return chain.proceed();
                });
            }
        }

        Class<?> userCenterFragment = session.findOptionalClass(
                "cn.nubia.neostore.ui.usercenter.UserCenterFragment");
        if (userCenterFragment != null) {
            session.hookAny(userCenterFragment, new String[]{"w0", "onCreateView"}, chain -> {
                Object res = chain.proceed();
                if (res instanceof View) {
                    hideViewByName((View) res, session.packageName(), "rec_ads_view");
                }
                return res;
            }, LayoutInflater.class, ViewGroup.class, Bundle.class);
        }
        session.log("NEOSTORE_HIDE_MINE_RECOMMEND_INSTALLED");
    }

    /** Suppress rolling promotional hot-search hints in the Home & Search top search bar. */
    private static void installHideSearchHint(HookSession session) {
        Class<?> searchEngine = session.findOptionalClass("cn.nubia.neostore.model.y2");
        if (searchEngine != null) {
            session.hook(searchEngine, "c", chain -> null);
        }
        Class<?> keywordModel = session.findOptionalClass("cn.nubia.neostore.model.u1");
        Class<?> homeActivity = session.findOptionalClass("cn.nubia.neostore.ui.main.HomeActivity");
        if (homeActivity != null) {
            if (keywordModel != null) {
                session.hook(homeActivity, "showSearchHint", chain -> null, keywordModel);
            } else {
                session.hook(homeActivity, "showSearchHint", chain -> null);
            }
        }
        Class<?> neoSearchActivity = session.findOptionalClass(
                "cn.nubia.neostore.ui.search.NeoSearchActivity");
        if (neoSearchActivity != null) {
            if (keywordModel != null) {
                session.hook(neoSearchActivity, "showSearchHint", chain -> null, keywordModel);
            } else {
                session.hook(neoSearchActivity, "showSearchHint", chain -> null);
            }
        }
        Class<?> customSearchView = session.findOptionalClass(
                "cn.nubia.neostore.view.CustomSearchView");
        if (customSearchView != null && keywordModel != null) {
            session.hook(customSearchView, "setHint", chain -> null, keywordModel);
        }
        session.log("NEOSTORE_HIDE_SEARCH_HINT_INSTALLED");
    }

    /**
     * Remove Hot Search ("热门搜索"), Discover More Apps ("发现更多应用"), and Hot Search Words
     * ("搜索热词") under the search box while keeping Search History intact and instant.
     */
    private static void installHideSearchDiscover(HookSession session) {
        // 1. Short-circuit HotSearchPresenter.C() directly to SearchEngine.b() (local search
        // history) so no network requests, spinner flash, or cache fallback occur.
        Class<?> hotPresenter = session.findOptionalClass("d1.a");
        if (hotPresenter != null) {
            session.hook(hotPresenter, "C", chain -> {
                Object engine = HookValues.readField(chain.getThisObject(), "p");
                if (engine != null) {
                    HookValues.invokeNoArg(engine, "b");
                }
                return null;
            });
        }

        // 2. Block "发现更多应用" HorizontalAppsView(UPDATE_PAGE_SEARCH_TOPIC) loader.
        Class<?> horizontalApps = session.findOptionalClass(
                "cn.nubia.neostore.view.HorizontalAppsView");
        Class<?> topicEnum = session.findOptionalClass("cn.nubia.neostore.model.e3");
        if (horizontalApps != null) {
            Method reqMethod = topicEnum != null
                    ? session.findStructuralMethod(
                            horizontalApps, new String[]{"d"}, void.class, Boolean.FALSE, topicEnum)
                    : findSingleEnumArgMethod(horizontalApps, "d");
            if (reqMethod != null) {
                session.hook(reqMethod, chain -> {
                    Object topic = HookValues.arg(chain, 0);
                    Object self = chain.getThisObject();
                    boolean isSearchDiscover = "UPDATE_PAGE_SEARCH_TOPIC".equals(String.valueOf(topic))
                            || "搜索页发现更多应用".equals(HookValues.readField(self, "p"));
                    if (isSearchDiscover) {
                        if (self instanceof View) {
                            ((View) self).setVisibility(View.GONE);
                        }
                        return null;
                    }
                    return chain.proceed();
                });
            }
        }

        // 3. View-layer guards in HotWordAndHistoryFragment (preserves liner_recent_search).
        Class<?> hotFragment = session.findOptionalClass(
                "cn.nubia.neostore.ui.search.HotWordAndHistoryFragment");
        if (hotFragment != null) {
            session.hookStructural(hotFragment, new String[]{"P"},
                    void.class, Boolean.FALSE, chain -> null, List.class);
            session.hookStructural(hotFragment, new String[]{"C"},
                    void.class, Boolean.FALSE, chain -> null, Map.class);
            session.hook(hotFragment, "onCreateView", chain -> {
                Object res = chain.proceed();
                if (res instanceof View) {
                    View root = (View) res;
                    hideViewByName(root, session.packageName(), "hotapp_layout");
                    hideViewByName(root, session.packageName(), "hot_layout");
                    hideViewByName(root, session.packageName(), "horizontal_recommend_view");
                }
                return res;
            }, LayoutInflater.class, ViewGroup.class, Bundle.class);
        }
        session.log("NEOSTORE_HIDE_SEARCH_DISCOVER_INSTALLED");
    }

    private static Method findSingleEnumArgMethod(Class<?> type, String preferredName) {
        if (type == null) {
            return null;
        }
        Method matched = null;
        int count = 0;
        try {
            for (Method m : type.getDeclaredMethods()) {
                if (Modifier.isStatic(m.getModifiers()) || m.isSynthetic() || m.isBridge()) {
                    continue;
                }
                if (m.getParameterCount() == 1
                        && Enum.class.isAssignableFrom(m.getParameterTypes()[0])
                        && m.getReturnType() == void.class) {
                    if (preferredName != null && preferredName.equals(m.getName())) {
                        return m;
                    }
                    matched = m;
                    count++;
                }
            }
        } catch (Throwable ignored) {
            return null;
        }
        return count == 1 ? matched : null;
    }

    private static void hideViewByName(View root, String packageName, String viewName) {
        View target = HookValues.findView(root, packageName, viewName);
        if (target != null) {
            target.setVisibility(View.GONE);
        }
    }

    /** Keep NeoGameCenter's local status model in the joined/active state. */
    private static void installLocalSvip(HookSession session) {
        Class<?> manager = session.findClass("t0.a");
        Class<?> statusType = session.findClass("t0.d");
        Class<?> cardType = session.findClass("t0.f");
        Object localStatus = newInstance(statusType);
        Object localCard = newInstance(cardType);

        if (localStatus != null) {
            // t0.d.f is the server membership status.  The shipped model's
            // own predicates are: 0 = not joined, 2 = expired, 1 = joined.
            // 3 is an intermediate/unknown value and is not the joined state
            // (t0.a.m() ultimately checks d.n(), which is f == 1).
            HookValues.invoke(localStatus, "u", 1);
            // Fill the fields consumed by UserCenterFragment.updateSvipView().
            // Leaving the JSON model's end_date/logo fields null produces the
            // reported “null 到期” text even when the status predicate is
            // joined.
            HookValues.invoke(localStatus, "p", "2099-12-31");
            HookValues.invoke(localStatus, "q", "");
            HookValues.invoke(localStatus, "r", 0);
            HookValues.invoke(localStatus, "s", 0.0d);
            HookValues.invoke(localStatus, "t", System.currentTimeMillis());
            HookValues.invoke(localStatus, "v", 0.0d);
            HookValues.invoke(localStatus, "o", 0);
            session.hook(manager, "i", chain -> localStatus);
            session.hook(statusType, "u", chain ->
                    HookValues.proceedWithArgument(chain, 0, 1), int.class);
            session.hook(statusType, "g", chain -> 1);
            // Keep the predicates consistent with t0/d.smali: l() is the
            // explicit expired branch used by UserCenterFragment, so it must
            // never be forced true for a local joined account.
            session.hook(statusType, "j", chain -> Boolean.TRUE);
            session.hook(statusType, "k", chain -> Boolean.FALSE);
            session.hook(statusType, "l", chain -> Boolean.FALSE);
            session.hook(statusType, "m", chain -> Boolean.FALSE);
            session.hook(statusType, "n", chain -> Boolean.TRUE);
        }

        // UserCenterPresenter does not only consume t0.d directly. It also
        // asks the singleton manager for k()/l()/m(); those methods read the
        // manager's private server object and therefore bypass the i() return
        // hook above. Force the manager's final state decision as well.
        session.hook(manager, "k", chain -> Boolean.FALSE);
        session.hook(manager, "l", chain -> Boolean.FALSE);
        session.hook(manager, "m", chain -> Boolean.TRUE);

        if (statusType != null) {
            // a()/d() are benefit-count/over-date fields, not the membership
            // status. Keep them valid for the joined display model.
            session.hook(statusType, "a", chain -> 0);
            session.hook(statusType, "d", chain -> 0);
            session.hook(statusType, "g", chain -> 1);
        }

        if (localCard != null) {
            HookValues.invoke(localCard, "z", true);
            HookValues.invoke(localCard, "y", 999999.0d);
            session.hook(manager, "f", chain -> {
                chain.proceed();
                return localCard;
            });
        }
        if (cardType != null) {
            // r() checks the card's positive balance and s() checks its active
            // flag. Both are used by the card UI before network data is ready.
            session.hook(cardType, "r", chain -> Boolean.TRUE);
            session.hook(cardType, "s", chain -> Boolean.TRUE);
        }

        // The actual Game Center user-center presenter is the abstract
        // j1.g base class (the log tag is UserCenterPresenter). Its callback
        // passes the server object directly to UserCenterFragment, bypassing
        // t0.a.i(). Replace that UI input with the same local joined model.
        Class<?> gameUserCenterPresenter = session.findOptionalClass("j1.g");
        if (gameUserCenterPresenter != null) {
            session.hook(gameUserCenterPresenter, "onShowMySvipSuccess", chain -> {
                Object view = HookValues.readField(chain.getThisObject(), "b");
                if (view != null) {
                    HookValues.invoke(view, "updateSvipView", localStatus);
                    session.log("NEOGAME_SVIP_JOINED_VIEW_FORCED");
                }
                return null;
            }, statusType);
        }
        // UserCenterActivity itself implements the UI interface but its
        // updateSvipView() is an empty shell; the visible status is rendered
        // by the activity's TextViews. Force the displayed membership label
        // and date after the presenter callback so the page cannot retain the
        // server's null/expired text.
        Class<?> userCenterActivity = session.findOptionalClass(
                "cn.nubia.neostore.ui.usercenter.UserCenterActivity");
        if (userCenterActivity != null) {
            session.hook(userCenterActivity, "onResume", chain -> {
                Object result = chain.proceed();
                Object owner = chain.getThisObject();
                View decor = owner instanceof android.app.Activity
                        ? ((android.app.Activity) owner).getWindow().getDecorView() : null;
                View vipStatus = HookValues.findView(decor, session.packageName(), "tv_vip_status");
                if (vipStatus instanceof android.widget.TextView) {
                    ((android.widget.TextView) vipStatus).setText("超级会员 · 有效期至 2099-12-31");
                }
                session.log("NEOGAME_SVIP_ACTIVITY_STATUS_FORCED");
                return result;
            });
        }
        // The presenter updates tv_vip_status after onResume, replacing the
        // local text with “消费1元即可成为VIP”. Intercept only this concrete
        // resource so the asynchronous refresh cannot regress the visible
        // local-membership state.
        session.hook(TextView.class, "setText", chain -> {
            Object owner = chain.getThisObject();
            if (owner instanceof View
                    && "tv_vip_status".equals(HookValues.resourceEntryName((View) owner))) {
                return HookValues.proceedWithArgument(chain, 0,
                        "超级会员 · 有效期至 2099-12-31");
            }
            return chain.proceed();
        }, CharSequence.class);
        session.hook(TextView.class, "setText", chain -> {
            Object owner = chain.getThisObject();
            if (owner instanceof View
                    && "tv_vip_status".equals(HookValues.resourceEntryName((View) owner))) {
                return HookValues.proceedWithArgument(chain, 0,
                        "超级会员 · 有效期至 2099-12-31");
            }
            return chain.proceed();
        }, int.class);
        session.log("NEOGAME_LOCAL_SVIP_ENABLED");
    }

    private static Object newInstance(Class<?> type) {
        if (type == null) {
            return null;
        }
        try {
            java.lang.reflect.Constructor<?> constructor = type.getDeclaredConstructor();
            constructor.setAccessible(true);
            return constructor.newInstance();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void installDownloadQueueOptimization(HookSession session) {
        try {
            int requested = HookValues.clamp(
                    session.config().getInt("neostore_download_count", 5), 1, 32);
            boolean gameCenter = "cn.nubia.neogamecenter".equals(session.packageName());
            boolean installed = false;

            if (gameCenter) {
                // NeoGameCenter ships the downloader under n0.* and o4.* packages.
                // h()/t0()/H() return int thread-count / mode.
                Class<?> config = session.findOptionalClass("n0.j0", "n0.t0");
                if (config != null) {
                    session.hook(config, "h", chain -> requested);
                    session.hook(config, "t0", chain -> requested);
                    session.hook(config, "H", chain -> requested);
                    installed = true;
                }
                Class<?> queue = session.findOptionalClass("o4.j", "p4.j");
                if (queue != null) {
                    session.hook(queue, "f", chain -> {
                        if (!chain.getArgs().isEmpty()) {
                            return HookValues.proceedWithArgument(chain, 0, requested);
                        }
                        return chain.proceed();
                    }, int.class);
                    installed = true;
                }
            } else {
                Class<?> config = session.findOptionalClass("cn.nubia.neostore.model.ConfigMgrImp");
                if (config != null) {
                    // H0() returns int (multi_download_thread_num).
                    // N0() returns int (getDownloadThreadNumber temperature-adjusted pool size).
                    // h() returns int (download_thread_mode).
                    session.hook(config, "H0", chain -> requested);
                    session.hook(config, "N0", chain -> requested);
                    session.hook(config, "h", chain -> requested);
                    installed = true;
                }
                Class<?> downloadService = session.findOptionalClass(
                        "cn.nubia.neostore.service.DownloadService");
                if (downloadService != null) {
                    session.hook(downloadService, "f", chain -> {
                        if (!chain.getArgs().isEmpty()) {
                            return HookValues.proceedWithArgument(chain, 0, requested);
                        }
                        return chain.proceed();
                    }, int.class);
                    installed = true;
                }
                Class<?> queue = session.findOptionalClass("p5.o", "o5.o");
                if (queue != null) {
                    session.hook(queue, "e", chain -> {
                        if (!chain.getArgs().isEmpty()) {
                            return HookValues.proceedWithArgument(chain, 0, requested);
                        }
                        return chain.proceed();
                    }, int.class);
                    installed = true;
                }
            }

            if (installed) {
                session.log("NEOSTORE_DOWNLOAD_QUEUE_HOOKED count=" + requested
                        + " target=" + session.packageName());
            } else {
                session.missing("download-thread-capability");
            }
        } catch (Throwable t) {
            session.log("NEOSTORE_DOWNLOAD_QUEUE_FAILED " + t.getMessage());
        }
    }

    private static void installSplashBypass(HookSession session) {
        if ("cn.nubia.neogamecenter".equals(session.packageName())) {
            installGameCenterSplashBypass(session);
            return;
        }
        // Do not finish the OEM SplashActivity from onCreate. Both NeoStore
        // and NeoGameCenter initialize their HomeActivity from the splash
        // callback; forcing that callback while the fragment is still being
        // created is what produces the reported black window. Let the OEM
        // state machine close itself and only report an ad as unavailable.
        Class<?> gromoreSplash = session.findClass("com.alex.AlexGromoreSplashAdapter");
        if (gromoreSplash != null) {
            session.hook(gromoreSplash, "isAdReady", chain -> Boolean.FALSE);
        }

        // RedMagicOS 11's shipped store path does not use the Alex adapter for the
        // launch ad. SplashFragment creates the SSP SplashAd (n(j2.e, boolean, long) in
        // NeoStore 4.9.7; g0(g2.d, boolean, long) in older builds), image splash
        // W(String, boolean, long), or common splash h0(...). Complete the OEM no-data
        // transition (J() in 4.9.7; G()/V() in older builds) instead of showing the ad.
        Class<?> splashFragment = session.findOptionalClass(
                "cn.nubia.neostore.ui.start.SplashFragment");
        Class<?> splashModel = session.findOptionalClass("j2.e", "g2.d");
        if (splashFragment != null) {
            HookSession.HookCallback skipSplashTransition = chain -> {
                Object owner = chain.getThisObject();
                if (HookValues.findNoArgMethod(owner, "J") != null) {
                    HookValues.invokeNoArg(owner, "J");
                } else if (HookValues.findNoArgMethod(owner, "V") != null) {
                    HookValues.invokeNoArg(owner, "V");
                } else if (HookValues.findNoArgMethod(owner, "G") != null) {
                    HookValues.invokeNoArg(owner, "G");
                }
                return null;
            };
            if (splashModel != null) {
                session.hookAny(splashFragment, new String[]{"n", "g0"},
                        skipSplashTransition, splashModel, boolean.class, long.class);
            }
            if (!session.findMethods(splashFragment, "W",
                    String.class, boolean.class, long.class).isEmpty()) {
                session.hook(splashFragment, "W", skipSplashTransition,
                        String.class, boolean.class, long.class);
            }
            if (!session.findMethods(splashFragment, "h0",
                    String.class, String.class, String.class, String.class,
                    String.class, String.class, boolean.class).isEmpty()) {
                session.hook(splashFragment, "h0", skipSplashTransition,
                        String.class, String.class, String.class, String.class,
                        String.class, String.class, boolean.class);
            }
            session.hook(splashFragment, "onCreateView", chain -> {
                Object result = chain.proceed();
                if (result instanceof View) {
                    View splash = HookValues.findView((View) result,
                            session.packageName(), "splash");
                    if (splash != null) {
                        splash.setVisibility(View.GONE);
                    }
                }
                return result;
            }, android.view.LayoutInflater.class, android.view.ViewGroup.class,
                    android.os.Bundle.class);
            session.log("NEOSTORE_SSP_SPLASH_AD_DISABLED model="
                    + (splashModel != null ? splashModel.getName() : "none"));
        }

        // The post-home recommendation is a DialogFragment and does not use
        // the banner factory. Suppress its show entry while keeping normal
        // FragmentManager operation.
        Class<?> popup = session.findOptionalClass(
                "cn.nubia.neostore.ui.popupad.PopupAdFragment");
        Class<?> fragmentManager = session.findOptionalClass(
                "androidx.fragment.app.FragmentManager");
        Class<?> popupModel = session.findOptionalClass("cn.nubia.neostore.model.t0");
        Class<?> popupData = session.findOptionalClass("cn.nubia.neostore.model.s0");
        if (popup != null && fragmentManager != null
                && popupModel != null && popupData != null) {
            session.hook(popup, "O0", chain -> null,
                    fragmentManager, popupModel, popupData);
            session.log("NEOSTORE_POPUP_AD_DISABLED");
        } else if (popup != null) {
            Class<?> currentPopupData = session.findOptionalClass("n0.q0");
            if (currentPopupData != null) {
                session.hook(popup, "O0", chain -> null,
                        Map.class, currentPopupData);
                session.log("NEOSTORE_POPUP_AD_DISABLED model="
                        + currentPopupData.getName());
            }
        }

        // NeoStore's PopupAdHelper (i2.b2 in 4.9.7; f2.a2 in older builds) handles
        // both banner popups via f(Activity, t0) and SSP insert ads via
        // onGetPopupAdSuccess(r0). Suppress both so neither PopupAdFragment nor
        // native insert-ad windows can be shown after reaching HomeActivity.
        Class<?> popupController = session.findOptionalClass("i2.b2", "f2.a2");
        Class<?> popupHostActivity = session.findOptionalClass("android.app.Activity");
        Class<?> popupModelType = session.findOptionalClass(
                "cn.nubia.neostore.model.t0");
        if (popupController != null && popupHostActivity != null
                && popupModelType != null) {
            session.hook(popupController, "f", chain -> null,
                    popupHostActivity, popupModelType);
            for (Method m : session.findMethods(popupController, "onGetPopupAdSuccess")) {
                session.hook(m, chain -> null);
            }
            session.log("NEOSTORE_POPUP_CONTROLLER_DISABLED class=" + popupController.getName());
        }

        session.log("NEOSTORE_SPLASH_AD_READY_BYPASS_HOOKED");
    }

    private static void installGameCenterSplashBypass(HookSession session) {
        Class<?> splashFragment = session.findOptionalClass(
                "cn.nubia.neostore.ui.start.SplashFragment");
        Class<?> splashModel = session.findOptionalClass("s2.c");
        if (splashFragment == null || splashModel == null) {
            session.missing("game-center-splash-capability");
            return;
        }
        session.hook(splashFragment, "H0", chain -> {
            // V() is the game-center no-ad transition used by SplashActivity.
            HookValues.invokeNoArg(chain.getThisObject(), "V");
            return null;
        }, splashModel, boolean.class, long.class);
        session.hook(splashFragment, "onCreateView", chain -> {
            Object result = chain.proceed();
            if (result instanceof View) {
                ((View) result).setVisibility(View.GONE);
            }
            return result;
        }, android.view.LayoutInflater.class, ViewGroup.class, Bundle.class);
        session.log("NEOGAMECENTER_SPLASH_AD_DISABLED");
    }

    private static void installAdRemoval(HookSession session) {
        Class<?> sspManager = session.findOptionalClass("com.huanju.ssp.sdk.AdManager");
        if (sspManager != null) {
            session.hook(sspManager, "showBanner", chain -> null,
                    Activity.class, String.class, int.class);
            session.hook(sspManager, "showInsertAdView", chain -> null,
                    Activity.class, String.class);
            Class<?> splashAd = session.findOptionalClass(
                    "com.huanju.ssp.sdk.normal.SplashAd");
            Class<?> adListener = session.findOptionalClass(
                    "com.huanju.ssp.sdk.listener.AdListener");
            if (splashAd != null) {
                session.hook(sspManager, "showSplashAd", chain -> null,
                        Activity.class, splashAd);
                if (adListener != null) {
                    session.hook(sspManager, "showSplashAd", chain -> null,
                            Activity.class, splashAd, adListener);
                }
            }
            session.hook(sspManager, "showSplashAd", chain -> null,
                    Activity.class, Class.class, String.class);
            if (adListener != null) {
                session.hook(sspManager, "showBanner", chain -> null,
                        Activity.class, String.class, int.class, adListener,
                        boolean.class);
                session.hook(sspManager, "showInsertAdView", chain -> null,
                        Activity.class, String.class, adListener);
                session.hook(sspManager, "showSplashAd", chain -> null,
                        Activity.class, Class.class, String.class, adListener);
                session.hook(sspManager, "showSplashAd", chain -> null,
                        Activity.class, Class.class, String.class, adListener, int.class);
            }
            session.log("NEOSTORE_SSP_BANNER_AND_SPLASH_DISABLED");
        }

        Class<?> homeActivity = session.findOptionalClass(
                "cn.nubia.neostore.ui.main.HomeActivity");
        if (homeActivity != null) {
            session.hook(homeActivity, "onResume", chain -> {
                Object result = chain.proceed();
                Object owner = chain.getThisObject();
                if (owner instanceof Activity) {
                    View decor = ((Activity) owner).getWindow().getDecorView();
                    scheduleStoreAdViewCleanup(session, decor);
                }
                return result;
            });
            session.hook(homeActivity, "A0", chain -> {
                Object result = chain.proceed();
                Object owner = chain.getThisObject();
                if (owner instanceof Activity) {
                    scheduleStoreAdViewCleanup(session,
                            ((Activity) owner).getWindow().getDecorView());
                }
                return result;
            });
        }

        Class<?> homeBanner = session.findOptionalClass(
                "cn.nubia.neostore.ui.main.view.banner.fragment.HomeWeisuoBannerAutoPlayFragment");
        if (homeBanner != null) {
            session.hook(homeBanner, "A0", chain -> {
                Object result = chain.proceed();
                if (result instanceof View) {
                    ((View) result).setVisibility(View.GONE);
                }
                return result;
            }, android.view.LayoutInflater.class, ViewGroup.class, Bundle.class);
        }
        Class<?> homeCarousel = session.findOptionalClass(
                "cn.nubia.neostore.ui.main.view.banner.HomeWeisuoCarouselViewPager");
        if (homeCarousel != null) {
            session.hook(homeCarousel, "onAttachedToWindow", chain -> {
                Object result = chain.proceed();
                if (chain.getThisObject() instanceof View) {
                    ((View) chain.getThisObject()).setVisibility(View.GONE);
                }
                return result;
            });
        }


        // 2. Banner & Interstitial Gromore Ad Adapters
        Class<?> bannerAdapter = session.findClass("com.alex.AlexGromoreBannerAdapter");
        if (bannerAdapter != null) {
            session.hook(bannerAdapter, "getBannerView", chain -> {
                Object result = chain.proceed();
                if (result instanceof View) {
                    ((View) result).setVisibility(View.GONE);
                }
                return result;
            });
        }

        Class<?> interstitial = session.findClass("com.alex.AlexGromoreInterstitialAdapter");
        if (interstitial != null) {
            session.hook(interstitial, "isAdReady", chain -> Boolean.FALSE);
        }

        Class<?> nativeAdapter = session.findClass("com.alex.AlexGromoreNativeAdapter");
        session.hook(nativeAdapter, "isAdReady", chain -> Boolean.FALSE);
        Class<?> rewardedAdapter = session.findClass(
                "com.alex.AlexGromoreRewardedVideoAdapter");
        session.hook(rewardedAdapter, "isAdReady", chain -> Boolean.FALSE);

        // NeoGameCenter's visible top carousel is not always backed by the
        // Alex/Gromore adapters above. In the shipped build, ad-type banner
        // items enter through the Huanju SSP factory enum s2.f and are
        // created by d(Activity,String). Keep the OEM BannerAd object and
        // hide only its returned View: callers still receive the object they
        // expect, while the ad cannot paint over the page or break the
        // surrounding game-list initialization.
        if ("cn.nubia.neogamecenter".equals(session.packageName())) {
            // s2.f is a NeoGameCenter-only SSP factory.  Do not resolve it in
            // NeoStore: both packages use this adapter, but the application
            // center does not ship the game-center class and must not emit a
            // false CAPABILITY_MISSING/HOOK_FAILED diagnostic.
            Class<?> sspBannerFactory = session.findOptionalClass("s2.f");
            if (sspBannerFactory != null) {
                session.hook(sspBannerFactory, "d", chain -> {
                    Object result = chain.proceed();
                    Object adView = HookValues.invokeNoArg(result, "getAdView");
                    if (adView instanceof View) {
                        ((View) adView).setVisibility(View.GONE);
                    }
                    return result;
                }, Activity.class, String.class);
                session.log("NEOSTORE_SSP_BANNER_ADS_DISABLED");
            }

            // PopupAdHelper.i(Activity, q0) is the actual post-home entry
            // observed on the current build. It creates PopupAdFragment and
            // calls its O0() later, so blocking only O0() is too late for the
            // helper's own banner path.
            Class<?> popupHelper = session.findOptionalClass("r2.z1");
            Class<?> popupActivity = session.findOptionalClass(
                    "androidx.fragment.app.FragmentActivity");
            Class<?> popupData = session.findOptionalClass("n0.q0");
            if (popupHelper != null && popupActivity != null && popupData != null) {
                session.hook(popupHelper, "i", chain -> null,
                        popupActivity, popupData);
                session.log("NEOSTORE_POPUP_HELPER_DISABLED");
            }
        }

        // The current build's main banner adapter is an AnyThink custom
        // adapter backed by Huanju SSP. It can create/show an ad without
        // passing through s2.f or AlexGromore.
        Class<?> nbAdBanner = session.findOptionalClass(
                "com.nubia.ad.adapter.NBADBannerAdapter");
        if (nbAdBanner != null) {
            session.hook(nbAdBanner, "loadCustomNetworkAd", chain -> null,
                    Context.class, Map.class, Map.class);
            session.log("NEOSTORE_NBAD_BANNER_ADS_DISABLED");
        }

        session.log("NEOSTORE_IN_APP_ADS_REMOVED");
    }

    private static void installGameCenterAdRemoval(HookSession session) {
        String[] bannerClasses = new String[]{
                "cn.nubia.neostore.ui.main.GPBannerAutoPlayFragment",
                "cn.nubia.neostore.ui.main.view.banner.fragment.HomeDefaultBannerAutoPlayFragment",
                "cn.nubia.neostore.ui.main.HomeRecFragment"
        };
        for (String name : bannerClasses) {
            Class<?> banner = session.findOptionalClass(name);
            if (banner != null) {
                session.hook(banner, "onCreateView", chain -> {
                    Object result = chain.proceed();
                    if (result instanceof View) {
                        ((View) result).setVisibility(View.GONE);
                    }
                    return result;
                }, android.view.LayoutInflater.class, ViewGroup.class, Bundle.class);
                session.log("NEOGAMECENTER_BANNER_AD_DISABLED class=" + name);
            }
        }

        Class<?> hub = session.findOptionalClass(
                "cn.nubia.neostore.ui.newstart.NewStartHubFragment");
        if (hub != null) {
            session.hook(hub, "N0", chain -> {
                Object result = chain.proceed();
                if (result instanceof View) {
                    ((View) result).setVisibility(View.GONE);
                }
                return result;
            }, android.view.LayoutInflater.class, ViewGroup.class, Bundle.class);
            session.log("NEOGAMECENTER_NEWSTART_AD_DISABLED");
        }
    }

    private static void scheduleStoreAdViewCleanup(HookSession session, View root) {
        if (root == null) {
            return;
        }
        for (int attempt = 0; attempt <= 60; attempt++) {
            final long delay = attempt * 100L;
            root.postDelayed(() -> {
                View banner = HookValues.findView(root, session.packageName(),
                        "image_viewpager_parent");
                if (banner != null) {
                    banner.setVisibility(View.GONE);
                }
                View floating = HookValues.findView(root, session.packageName(),
                        "float_layout_root");
                if (floating != null) {
                    floating.setVisibility(View.GONE);
                }
            }, delay);
        }
    }
}
