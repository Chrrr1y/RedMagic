package dev.lackluster.redmagichelper.hook.adapters;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import dev.lackluster.redmagichelper.hook.HostAdapter;
import dev.lackluster.redmagichelper.hook.HookSession;

/** Dual-app support hooks copied as capability-based method resolutions. */
public final class DoubleAppAdapter implements HostAdapter {
    @Override
    public void install(HookSession session) {
        Class<?> update = session.findClass("com.zte.cn.doubleapp.common.UpdateUtils");
        if (session.config().getBoolean("double_any_app", false)) {
            session.hook(update, "getSupportApps", chain -> {
                Object original = chain.proceed();
                Object owner = chain.getThisObject();
                Object context = HookValues.readField(owner, "mContext", "context");
                if (context instanceof Context) {
                    PackageManager pm = ((Context) context).getPackageManager();
                    Set<String> result = new LinkedHashSet<>();
                    if (original instanceof List<?>) {
                        for (Object item : (List<?>) original) {
                            if (item instanceof String) {
                                String pkg = ((String) item).trim();
                                if (!pkg.isEmpty() && !isProtectedSystemPackage(pkg)) {
                                    result.add(pkg);
                                }
                            }
                        }
                    }
                    // Only expose user-installed launchable apps; adding system packages
                    // (e.g. "android", "cn.nubia.gamelauncher", "com.android.intentresolver")
                    // pollutes Settings.Global.doubleapp_package_name, causing ActivityStarterMifavor
                    // to hijack ACTION_CHOOSER (ShareSheet) and ApplicationPackageManagerMifavor
                    // to fall back user-999 queries to user 0 inside GameSpace.
                    for (PackageInfo info : pm.getInstalledPackages(0)) {
                        if (isEligibleCloneTarget(pm, info)) {
                            result.add(info.packageName);
                        }
                    }
                    return new ArrayList<>(result);
                }
                return original;
            });
        }
        Class<?> utils = session.findClass("com.zte.cn.doubleapp.common.Utils");
        if (session.config().getBoolean("rm_low_memory_limit", false)) {
            session.hook(utils, "showLimitedApps", chain -> null, Context.class);
        }
        session.log("DOUBLE_APP_CAPABILITY_SCAN_COMPLETE");
    }

    private static boolean isEligibleCloneTarget(PackageManager pm, PackageInfo info) {
        if (info == null || info.packageName == null || info.applicationInfo == null) {
            return false;
        }
        String pkg = info.packageName;
        if (isProtectedSystemPackage(pkg)) {
            return false;
        }
        int flags = info.applicationInfo.flags;
        boolean isSystem = (flags & (ApplicationInfo.FLAG_SYSTEM
                | ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0;
        if (isSystem) {
            return false;
        }
        try {
            return pm.getLaunchIntentForPackage(pkg) != null;
        } catch (Throwable ignored) {
            return false;
        }
    }

    static boolean isProtectedSystemPackage(String pkg) {
        if (pkg == null || pkg.isEmpty()) {
            return true;
        }
        return "android".equals(pkg)
                || pkg.startsWith("com.android.")
                || pkg.startsWith("android.")
                || pkg.startsWith("com.zte.")
                || pkg.startsWith("cn.zte.")
                || pkg.startsWith("com.nubia.")
                || pkg.startsWith("cn.nubia.")
                || pkg.startsWith("com.google.android.gms")
                || pkg.startsWith("com.google.android.gsf")
                || pkg.startsWith("com.google.android.webview")
                || "com.tencent.soter.soterserver".equals(pkg)
                || "dev.lackluster.redmagichelper".equals(pkg);
    }
}
