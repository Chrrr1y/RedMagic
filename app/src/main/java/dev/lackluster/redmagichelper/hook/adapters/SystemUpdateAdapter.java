package dev.lackluster.redmagichelper.hook.adapters;

import android.app.Activity;
import android.app.Application;
import android.app.job.JobParameters;
import android.app.job.JobService;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.res.AssetFileDescriptor;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.os.SystemClock;
import android.view.Menu;
import android.view.MenuItem;
import android.widget.Toast;

import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import dev.lackluster.redmagichelper.hook.HookSession;
import dev.lackluster.redmagichelper.hook.HostAdapter;
import dev.lackluster.redmagichelper.util.HookLog;

/**
 * System-update interception and OTA direct-link auto-copy hooks for {@code com.zte.zdm}.
 *
 * <p>Intercepts ZTE's OMA-DM FUMO check/download lifecycle, background alarms/jobs/receivers,
 * settings badge broadcasts, and A/B {@code UpdateEngine} payload application, while capturing
 * the real HTTP/HTTPS {@code objectURI} both at DD XML parse time and at payload apply time.
 */
public final class SystemUpdateAdapter implements HostAdapter {
    private static final long COPY_DEDUP_WINDOW_MS = 3000L;
    private static final long MANUAL_UI_CHECK_WINDOW_MS = 30_000L;
    private static final long LOCAL_UPDATE_ALLOW_WINDOW_MS = 120_000L;
    private static final String ACTION_REQUEST_UI_FUMO = "com.zte.zdm.REQUEST_UI_FUMO_SESSION";
    private static final Set<String> BLOCKED_BG_OPERATIONS = new HashSet<>(Arrays.asList(
            "com.zte.zdm.REQUEST_CI_FUMO_SESSION",
            "com.zte.zdm.REQUEST_NI_SESSION",
            "com.zte.zdm.REQUEST_NI_FUMO_SESSION",
            "com.zte.zdm.REQUEST_NO_SHOW_FUMO_SESSION",
            "com.zte.zdm.REQUEST_RESTART_LAST_FUMO_SESSION",
            "com.zte.zdm.REQUEST_AUTO_INSTALL",
            "com.zte.zdm.REQUEST_DATA_CONNECT_CHANGE",
            "com.zte.zdm.REQUEST_REDOWNLOAD_ERROR_DATA"
    ));
    private static final Pattern OBJECT_URI_PATTERN = Pattern.compile(
            "<objectURI>\\s*(?:<!\\[CDATA\\[)?\\s*(https?://[^<\\]\\s]+)",
            Pattern.CASE_INSENSITIVE
    );

    private static volatile String lastCopiedUrl;
    private static volatile long lastCopyTimeMs;
    private static volatile long lastManualUiCheckMs;
    private static volatile long localUpdateAllowedUntilMs;

    @Override
    public void install(HookSession session) {
        boolean disable = session.config().getBoolean("disable_system_update", false);
        boolean copyUrl = session.config().getBoolean("update_package_address", false);
        boolean localUpgrade = session.config().getBoolean("system_update_local_upgrade", false);
        if (!disable && !copyUrl && !localUpgrade) {
            session.log("SYSTEM_UPDATE_DISABLED");
            return;
        }

        if (copyUrl) {
            installUrlCaptureHooks(session);
        }
        if (disable) {
            installUpdateBlockHooks(session, copyUrl);
        }
        if (disable || copyUrl) {
            installPayloadHooks(session, disable, copyUrl);
        }
        if (localUpgrade) {
            installLocalUpdateMenuHooks(session);
        }
        session.log("SYSTEM_UPDATE_CAPABILITY_SCAN_COMPLETE");
    }

    static void markUserLocalUpdateAllowed() {
        localUpdateAllowedUntilMs = SystemClock.elapsedRealtime() + LOCAL_UPDATE_ALLOW_WINDOW_MS;
    }

    private static boolean isUserLocalUpdateAllowed() {
        return SystemClock.elapsedRealtime() <= localUpdateAllowedUntilMs;
    }

    private static void installLocalUpdateMenuHooks(HookSession session) {
        Class<?> mainActivity = session.findOptionalClass("com.zte.zdm.application.mmi.MainActivity");
        if (mainActivity == null) {
            return;
        }
        session.hook(mainActivity, "onCreateOptionsMenu", chain -> {
            Object result = chain.proceed();
            if (Boolean.TRUE.equals(result)) {
                Object owner = chain.getThisObject();
                Object menuArg = HookValues.arg(chain, 0);
                if (owner instanceof Activity && menuArg instanceof Menu) {
                    LocalUpdateHelper.injectMenuItem((Activity) owner, (Menu) menuArg);
                }
            }
            return result;
        }, Menu.class);

        session.hook(mainActivity, "onOptionsItemSelected", chain -> {
            Object itemArg = HookValues.arg(chain, 0);
            if (itemArg instanceof MenuItem
                    && ((MenuItem) itemArg).getItemId() == LocalUpdateHelper.LOCAL_UPDATE_MENU_ID) {
                Object owner = chain.getThisObject();
                if (owner instanceof Activity) {
                    LocalUpdateHelper.onLocalUpdateMenuClicked((Activity) owner, session);
                }
                return Boolean.TRUE;
            }
            return chain.proceed();
        }, MenuItem.class);

        session.hook(mainActivity, "onActivityResult", chain -> {
            int requestCode = HookValues.intArg(chain, 0, -1);
            if (requestCode == LocalUpdateHelper.LOCAL_UPDATE_REQUEST_CODE) {
                int resultCode = HookValues.intArg(chain, 1, Activity.RESULT_CANCELED);
                Object dataArg = HookValues.arg(chain, 2);
                Object owner = chain.getThisObject();
                if (owner instanceof Activity) {
                    LocalUpdateHelper.onFilePickerResult(
                            (Activity) owner,
                            resultCode,
                            dataArg instanceof Intent ? (Intent) dataArg : null,
                            session
                    );
                }
                return null;
            }
            return chain.proceed();
        }, int.class, int.class, Intent.class);
    }

    private static void installUrlCaptureHooks(HookSession session) {
        // 1. Capture OTA direct link as soon as the OMA Download Descriptor (DD XML) is parsed.
        Class<?> mediaBase = session.findOptionalClass("com.zte.zdm.engine.session.dl.media.b");
        if (mediaBase != null) {
            session.hookStructural(mediaBase, new String[]{"a"}, mediaBase, Boolean.TRUE, chain -> {
                Object result = chain.proceed();
                String url = extractMediaObjectUri(result);
                if (!isHttpUrl(url)) {
                    url = extractObjectUriFromXml(HookValues.stringArg(chain, 1));
                }
                if (isHttpUrl(url)) {
                    copyUrlToClipboard(session, url);
                }
                return result;
            }, int.class, String.class);
        }

        Class<?> mediaParser = session.findOptionalClass("com.zte.zdm.engine.session.dl.media.d");
        Class<?> mediaImpl = session.findOptionalClass("com.zte.zdm.engine.session.dl.media.c");
        if (mediaParser != null && mediaImpl != null) {
            session.hookStructural(mediaParser, new String[]{"b"}, mediaImpl, Boolean.TRUE, chain -> {
                Object result = chain.proceed();
                String url = extractMediaObjectUri(result);
                if (isHttpUrl(url)) {
                    copyUrlToClipboard(session, url);
                }
                return result;
            }, InputStream.class);
        }

        // 2. Capture objectURI whenever ZDM persists it into engine configuration.
        Class<?> engineConfig = session.findOptionalClass("com.zte.zdm.engine.configuration.a");
        if (engineConfig != null) {
            session.hookStructural(engineConfig, new String[]{"x"}, void.class, Boolean.FALSE, chain -> {
                String key = HookValues.stringArg(chain, 0);
                if ("objectURI".equals(key)) {
                    String url = HookValues.stringArg(chain, 1);
                    if (isHttpUrl(url)) {
                        copyUrlToClipboard(session, url);
                    }
                }
                return chain.proceed();
            }, String.class, String.class);
        }
    }

    private static void installUpdateBlockHooks(HookSession session, boolean copyUrl) {
        // 1. Block all background broadcast wakeups (alarms, boot/network, push, auto-update).
        String[] receivers = {
                "com.zte.zdm.application.autoupdate.AlarmReceiver",
                "com.zte.zdm.application.autoupdate.AutoUpdateSetReceiver",
                "com.zte.zdm.application.autoupdate.TimeChanged",
                "com.zte.zdm.application.receiver.DataConnectivityReceiver",
                "com.zte.zdm.application.receiver.IPPushReceiver",
                "com.zte.zdm.application.receiver.CTUpdateReceiver",
                "com.zte.zdm.application.receiver.AlarmEventReceiver",
                "com.zte.zdm.application.receiver.LockScreenReceiver"
        };
        for (String clsName : receivers) {
            Class<?> receiver = session.findOptionalClass(clsName);
            if (receiver != null) {
                hookAllReturn(session, receiver, "onReceive", null);
            }
        }

        Class<?> neoPush = session.findOptionalClass("com.zte.zdm.application.receiver.NeoPushReceiver");
        if (neoPush != null) {
            hookAllReturn(session, neoPush, "onReceivePassThroughMessage", null);
            hookAllReturn(session, neoPush, "processMessageCommand", null);
        }

        // 2. Block background JobService wakeups cleanly.
        Class<?> jobCls = session.findOptionalClass(
                "com.zte.zdm.application.jobs.DataConnectivityJobService");
        if (jobCls != null) {
            for (Method m : session.findMethods(jobCls, "onStartJob")) {
                session.hook(m, chain -> {
                    Object owner = chain.getThisObject();
                    Object params = HookValues.arg(chain, 0);
                    if (owner instanceof JobService && params instanceof JobParameters) {
                        try {
                            ((JobService) owner).jobFinished((JobParameters) params, false);
                        } catch (Throwable ignored) {
                        }
                    }
                    return Boolean.FALSE;
                });
            }
        }

        // 3. Block periodic check-update alarms, auto-update triggers, and night auto-reboots.
        Class<?> alarmUtil = session.findOptionalClass("com.zte.zdm.application.util.e0");
        if (alarmUtil != null) {
            hookAllReturn(session, alarmUtil, "g", null);
            session.hook(alarmUtil, "i", chain -> null, Context.class);
        }
        Class<?> autoInstall = session.findOptionalClass("com.zte.zdm.application.autoupdate.a");
        if (autoInstall != null) {
            session.hook(autoInstall, "a", chain -> null, Context.class);
            session.hook(autoInstall, "c", chain -> null);
            session.hook(autoInstall, "h", chain -> null, Context.class);
            session.hook(autoInstall, "j", chain -> null, Context.class);
        }
        Class<?> autoUpdate = session.findOptionalClass("com.zte.zdm.application.autoupdate.b");
        if (autoUpdate != null) {
            session.hook(autoUpdate, "b", chain -> null, Context.class);
            session.hook(autoUpdate, "f", chain -> null, Context.class);
            session.hook(autoUpdate, "o", chain -> null, Context.class);
            session.hook(autoUpdate, "r", chain -> null, Context.class);
            session.hook(autoUpdate, "g", chain -> Boolean.FALSE);
        }
        Class<?> firstBootUpdate = session.findOptionalClass("com.zte.zdm.application.autoupdate.c");
        if (firstBootUpdate != null) {
            session.hook(firstBootUpdate, "f", chain -> null, Context.class);
        }

        // 4. Block background FUMO session dispatch in ZdmServiceCaller & ZdmServiceHandler.
        Class<?> caller = session.findOptionalClass(
                "com.zte.zdm.application.services.ZdmServiceCaller");
        if (caller != null) {
            hookAllReturn(session, caller, "startServcieforCiFumoSession", null);
            hookAllReturn(session, caller, "startServcieforNiSession", null);
            hookAllReturn(session, caller, "startServcieforFumoSessionSkipWaiting", null);
            session.hook(caller, "startServiceForRestartLastSession", chain -> {
                Object byUser = HookValues.arg(chain, 0);
                if (copyUrl && Boolean.TRUE.equals(byUser)) {
                    lastManualUiCheckMs = SystemClock.elapsedRealtime();
                    return chain.proceed();
                }
                return null;
            }, boolean.class);
            session.hook(caller, "startServiceFor", chain -> {
                String op = HookValues.stringArg(chain, 0);
                if (BLOCKED_BG_OPERATIONS.contains(op)) {
                    return null;
                }
                return chain.proceed();
            }, String.class);
        }

        Class<?> handler = session.findOptionalClass(
                "com.zte.zdm.application.services.ZdmServiceHandler");
        if (handler != null) {
            hookAllReturn(session, handler, "programCiFumo", null);
            hookAllReturn(session, handler, "programNiSession", null);
            hookAllReturn(session, handler, "programUiFumoSkipWaiting", null);
            session.hook(handler, "programRestartDlFumoSession", chain -> {
                Object byUser = HookValues.arg(chain, 0);
                if (copyUrl && Boolean.TRUE.equals(byUser)) {
                    lastManualUiCheckMs = SystemClock.elapsedRealtime();
                    return chain.proceed();
                }
                return null;
            }, boolean.class);
            hookAllReturn(session, handler, "checkMandatoryUpdate", null);
            session.hook(handler, "programUiFumo", chain -> {
                lastManualUiCheckMs = SystemClock.elapsedRealtime();
                return chain.proceed();
            });
            session.hook(handler, "handleMessage", chain -> {
                Object msgObj = HookValues.arg(chain, 0);
                if (msgObj instanceof Message && ((Message) msgObj).obj instanceof Intent) {
                    Intent intent = (Intent) ((Message) msgObj).obj;
                    String op = intent.getStringExtra("OPERATION");
                    if ("com.zte.zdm.REQUEST_RESTART_LAST_FUMO_SESSION".equals(op)
                            && copyUrl
                            && intent.getBooleanExtra("START_SERVICE_BYUSER", false)) {
                        lastManualUiCheckMs = SystemClock.elapsedRealtime();
                        return chain.proceed();
                    }
                    if (BLOCKED_BG_OPERATIONS.contains(op)) {
                        return null;
                    }
                    if (ACTION_REQUEST_UI_FUMO.equals(op)) {
                        lastManualUiCheckMs = SystemClock.elapsedRealtime();
                    }
                }
                return chain.proceed();
            }, Message.class);
        }

        // 5. Intercept FumoSession DM server check cleanly: skipping requireDMSession() leaves
        // fumoOperation = NONE so performDmPhase() immediately finishes with "No Update Package"
        // without leaving the UI spinner stuck. When copyUrl is also enabled, permit only
        // user-initiated manual checks so the DD XML can be fetched and its objectURI copied.
        Class<?> fumoSession = session.findOptionalClass("com.zte.zdm.mos.fumo.FumoSession");
        if (fumoSession != null) {
            session.hook(fumoSession, "requireDMSession", chain -> {
                if (copyUrl && isRecentManualUiCheck()) {
                    return chain.proceed();
                }
                return null;
            });
            session.hook(fumoSession, "performInstallPhase", chain -> Boolean.FALSE);
        }

        // 6. Block non-streaming OTA zip download in dl.b.v() by transitioning cleanly to
        // TermState (field i) with OMA status 902 (USER_CANCELLED).
        Class<?> dlSession = session.findOptionalClass("com.zte.zdm.engine.session.dl.b");
        if (dlSession != null) {
            session.hook(dlSession, "v", chain -> {
                Object self = chain.getThisObject();
                if (copyUrl && self != null) {
                    Object media = HookValues.invokeNoArg(self, "getMedia");
                    String url = extractMediaObjectUri(media);
                    if (isHttpUrl(url)) {
                        copyUrlToClipboard(session, url);
                    }
                }
                abortDlSessionCleanly(self);
                return null;
            });
        }

        // 7. Suppress "new_update" FOTA badge broadcasts to Settings; convert to "cancel_update".
        Class<?> fotaBroadcaster = session.findOptionalClass("com.zte.zdm.application.util.y0");
        if (fotaBroadcaster != null) {
            for (String mName : new String[]{"b", "c", "d"}) {
                session.hook(fotaBroadcaster, mName, chain -> {
                    String state = HookValues.stringArg(chain, 1);
                    if ("new_update".equals(state)) {
                        return HookValues.proceedWithArgument(chain, 1, "cancel_update");
                    }
                    return chain.proceed();
                }, Context.class, String.class);
            }
        }

        // 8. Block RecoverySystem.installPackage as a final safeguard.
        Class<?> recoverySystem = session.findOptionalClass("android.os.RecoverySystem");
        if (recoverySystem != null) {
            hookAllReturn(session, recoverySystem, "installPackage", null);
        }
    }

    private static void installPayloadHooks(HookSession session, boolean disable, boolean copyUrl) {
        // Intercept ZTE's UpdateEngine wrapper directly so blocked updates don't overwrite
        // saved resume metadata or trigger redundant UpdateEngine binds.
        Class<?> abUtil = session.findOptionalClass("com.zte.abupdate.util.d");
        if (abUtil != null) {
            session.hookStructural(abUtil, new String[]{"a"}, void.class, Boolean.TRUE, chain -> {
                String url = HookValues.stringArg(chain, 0);
                if (copyUrl && isHttpUrl(url)) {
                    copyUrlToClipboard(session, url);
                }
                if (disable && isBlockedPayloadUrl(url)) {
                    notifyAbUpdateAborted(session);
                    return null;
                }
                return chain.proceed();
            }, String.class, long.class, long.class, String[].class);
        }

        // Also hook framework android.os.UpdateEngine.applyPayload (both overloads) as fallback.
        Class<?> updateEngine = session.findClass("android.os.UpdateEngine");
        if (updateEngine == null) {
            return;
        }
        session.hook(updateEngine, "applyPayload", chain -> {
            String url = HookValues.stringArg(chain, 0);
            if (copyUrl && isHttpUrl(url)) {
                copyUrlToClipboard(session, url);
            }
            if (disable && isBlockedPayloadUrl(url)) {
                notifyAbUpdateAborted(session);
                return null;
            }
            return chain.proceed();
        }, String.class, long.class, long.class, String[].class);

        if (disable && !session.findMethods(
                updateEngine, "applyPayload", AssetFileDescriptor.class, String[].class).isEmpty()) {
            session.hook(updateEngine, "applyPayload", chain -> {
                if (isUserLocalUpdateAllowed()) {
                    return chain.proceed();
                }
                notifyAbUpdateAborted(session);
                return null;
            }, AssetFileDescriptor.class, String[].class);
        }
    }

    private static boolean isRecentManualUiCheck() {
        long ts = lastManualUiCheckMs;
        return ts > 0 && (SystemClock.elapsedRealtime() - ts) <= MANUAL_UI_CHECK_WINDOW_MS;
    }

    private static boolean isHttpUrl(String url) {
        if (url == null) {
            return false;
        }
        String trimmed = url.trim();
        return trimmed.startsWith("http://") || trimmed.startsWith("https://");
    }

    private static boolean isBlockedPayloadUrl(String url) {
        if (url == null || url.trim().isEmpty()) {
            return true;
        }
        String trimmed = url.trim();
        if (isUserLocalUpdateAllowed() && trimmed.startsWith("file://")) {
            return false;
        }
        return trimmed.startsWith("http://")
                || trimmed.startsWith("https://")
                || trimmed.contains("/data/ota_package/");
    }

    private static String extractMediaObjectUri(Object media) {
        if (media == null) {
            return null;
        }
        Object direct = HookValues.invokeNoArg(media, "i");
        if (direct instanceof String && isHttpUrl((String) direct)) {
            return ((String) direct).trim();
        }
        Object fieldE = HookValues.readField(media, "e");
        if (fieldE instanceof String && isHttpUrl((String) fieldE)) {
            return ((String) fieldE).trim();
        }
        // Fallback scan for an HTTP(S) package URL if R8 renames fields in a future build.
        try {
            for (Field f : media.getClass().getDeclaredFields()) {
                if (f.getType() != String.class) {
                    continue;
                }
                f.setAccessible(true);
                Object val = f.get(media);
                if (val instanceof String) {
                    String s = ((String) val).trim();
                    if (isHttpUrl(s) && (s.endsWith(".zip") || s.contains(".zip?")
                            || s.contains("/ota") || s.contains("update"))) {
                        return s;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static String extractObjectUriFromXml(String xml) {
        if (xml == null || xml.isEmpty()) {
            return null;
        }
        Matcher matcher = OBJECT_URI_PATTERN.matcher(xml);
        if (matcher.find()) {
            String found = matcher.group(1);
            return found == null ? null : found.trim();
        }
        return null;
    }

    private static void abortDlSessionCleanly(Object dlSession) {
        if (dlSession == null) {
            return;
        }
        try {
            Object termState = HookValues.readField(dlSession, "i");
            if (termState != null) {
                HookValues.invoke(dlSession, "F", termState);
            }
            HookValues.invoke(dlSession, "E", Integer.valueOf(902));
        } catch (Throwable ignored) {
        }
    }

    private static void notifyAbUpdateAborted(HookSession session) {
        try {
            Class<?> abService = session.findOptionalClass("com.zte.abupdate.ABUpdateService");
            if (abService == null) {
                return;
            }
            Object callback = HookValues.invokeStatic(abService, "d");
            if (callback != null) {
                HookValues.invoke(callback, "onPayloadApplicationComplete", Integer.valueOf(1));
            }
        } catch (Throwable ignored) {
        }
    }

    private static void copyUrlToClipboard(HookSession session, String rawUrl) {
        if (rawUrl == null) {
            return;
        }
        final String url = rawUrl.trim();
        if (!isHttpUrl(url)) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (url.equals(lastCopiedUrl) && (now - lastCopyTimeMs) < COPY_DEDUP_WINDOW_MS) {
            return;
        }
        lastCopiedUrl = url;
        lastCopyTimeMs = now;

        final Context appContext = resolveHostContext(session);
        if (appContext == null) {
            HookLog.error(session.packageName(), "COPY_URL_NO_CONTEXT", null);
            return;
        }
        new Handler(Looper.getMainLooper()).post(() -> {
            try {
                ClipboardManager manager =
                        (ClipboardManager) appContext.getSystemService(Context.CLIPBOARD_SERVICE);
                if (manager != null) {
                    manager.setPrimaryClip(ClipData.newPlainText("SystemUpdateURL", url));
                    Toast.makeText(appContext, "已复制系统更新链接", Toast.LENGTH_SHORT).show();
                }
            } catch (Throwable error) {
                HookLog.error(session.packageName(), "COPY_URL_FAILED", error);
            }
        });
    }

    private static Context resolveHostContext(HookSession session) {
        try {
            Class<?> activityThread = Class.forName("android.app.ActivityThread");
            Method currentApp = activityThread.getMethod("currentApplication");
            Object app = currentApp.invoke(null);
            if (app instanceof Application) {
                return (Application) app;
            }
        } catch (Throwable ignored) {
        }
        try {
            Class<?> zdmApp = session.findOptionalClass("com.zte.zdm.application.App");
            if (zdmApp != null) {
                Object app = HookValues.invokeStatic(zdmApp, "b");
                if (app instanceof Context) {
                    return (Context) app;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static void hookAllReturn(
            HookSession session,
            Class<?> targetClass,
            String methodName,
            Object returnValue
    ) {
        for (Method m : session.findMethods(targetClass, methodName)) {
            session.hook(m, chain -> returnValue);
        }
    }
}
