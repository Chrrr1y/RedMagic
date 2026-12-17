package dev.lackluster.redmagichelper.hook.adapters;

import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.PorterDuff;
import android.graphics.Rect;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.DrawableWrapper;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.Icon;
import android.graphics.drawable.VectorDrawable;
import android.graphics.Typeface;
import android.media.session.MediaController;
import android.media.session.PlaybackState;
import android.os.Bundle;
import android.os.UserHandle;
import android.service.notification.StatusBarNotification;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.ViewParent;
import android.view.Window;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.RelativeLayout;
import android.widget.SeekBar;
import android.widget.TextClock;
import android.widget.TextView;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.Calendar;
import java.util.Locale;

import dev.lackluster.redmagichelper.config.ModuleConfig;
import dev.lackluster.redmagichelper.hook.HostAdapter;
import dev.lackluster.redmagichelper.hook.HookSession;
import dev.lackluster.redmagichelper.util.ClockPolicy;

/** SystemUI clock, volume-warning and notification-icon compatibility hooks. */
public final class SystemUiAdapter implements HostAdapter {
    private static final ThreadLocal<Boolean> TEXT_CLOCK_GUARD =
            ThreadLocal.withInitial(() -> false);
    private static final ThreadLocal<Boolean> FONT_SIZE_GUARD =
            ThreadLocal.withInitial(() -> false);
    private static final ThreadLocal<Boolean> DATE_SIZE_GUARD =
            ThreadLocal.withInitial(() -> false);

    @Override
    public void install(HookSession session) {
        ModuleConfig config = session.config();
        boolean aodSeconds = config.getBoolean("systemui_screen_off_show_seconds", false);
        boolean aodPeriod = config.getBoolean("systemui_screen_off_period", false)
                || config.getBoolean("systemui_screen_off_show_period", false);
        boolean statusbarPeriod = config.getBoolean(
                "statusbar_clock_pull_down_show_period", false);
        boolean statusbarSeconds = config.getBoolean("statusbar_clock_show_seconds", false)
                || config.getBoolean("systemui_statusbar_show_seconds", false);

        if (aodSeconds || aodPeriod) {
            installTextClock(session, aodSeconds, aodPeriod);
        }
        if (statusbarPeriod || statusbarSeconds) {
            installStatusBarClock(session, statusbarPeriod, statusbarSeconds);
        }
        if (config.getBoolean("volume_disable_safety_warning", false)) {
            Class<?> volume = session.findClass("com.android.systemui.volume.VolumeDialogImpl");
            session.hook(volume, "showSafetyWarningH", chain -> null, int.class);
        }
        if (config.getBoolean("disable_flag_secure", false)) {
            installFlagSecureBypass(session);
        }
        if (config.getBoolean("remove_alert_windows_notification", false)) {
            installAlertWindowNotificationBypass(session);
        }
        if (config.getBoolean("lockscreen_custom_font_switch", false)) {
            installLockScreenClockFont(session);
        }
        if (config.systemuiUseNativeNotificationIcon()) {
            installNativeNotificationIcon(session);
        }
        if (config.systemuiUseShadeNativeNotificationIcon()) {
            installShadeNativeNotificationIcon(session);
        }
        if (config.systemuiMaterialMediaPlayer()) {
            installMaterialMediaPlayer(session);
        }
        installNotificationLimit(session);
        session.log("SYSTEMUI_CAPABILITY_SCAN_COMPLETE");
    }

    /** Keep the notification's own smallIcon in the status bar & AOD instead of ZTE's themed app icon. */
    private static void installNativeNotificationIcon(HookSession session) {
        Class<?> extension = session.findOptionalClass(
                "com.zte.feature.notification.MfvNotificationExtKt");
        Class<?> notificationEntry = session.findOptionalClass(
                "com.android.systemui.statusbar.notification.collection.NotificationEntry");
        Class<?> statusBarIconView = session.findOptionalClass(
                "com.android.systemui.statusbar.StatusBarIconView");
        if (extension == null || notificationEntry == null || statusBarIconView == null) {
            session.missing("SYSTEMUI_NATIVE_NOTIFICATION_ICON_CLASSES_UNAVAILABLE");
            return;
        }

        // 1. Keep incoming Notification.getSmallIcon() instead of NotificationUtil.getAppIcon().
        session.hook(extension, "mfvDecideSmallIcon", chain -> {
            Object incoming = HookValues.arg(chain, 0);
            return incoming instanceof Icon ? incoming : chain.proceed();
        }, Icon.class, notificationEntry);

        // 2. Disable ZTE's colored rounded-square badge & 0.875x downscaling.
        session.hook(extension, "mfvShouldHaveBackground", chain -> Boolean.FALSE, statusBarIconView);

        // 3. Replicate ZTE's CTS branch directly without calling proceed() so ZTE does not
        // decode launcher icons on the UI thread before we clear them. Also enforce FIT_CENTER
        // so oversized native smallIcons are not cropped to transparent center pixels.
        session.hook(extension, "mfvUpdateBackground", chain -> {
            Object iconView = HookValues.arg(chain, 0);
            if (iconView instanceof View) {
                View view = (View) iconView;
                if (view.getBackground() != null) {
                    view.setBackground(null);
                }
            }
            if (iconView instanceof ImageView) {
                ImageView iv = (ImageView) iconView;
                if (iv.getScaleType() == ImageView.ScaleType.CENTER) {
                    iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
                }
            }
            if (iconView != null) {
                boolean wasAppIcon = HookValues.invokeBoolean(iconView, "getUseAppIcon");
                boolean missingDrawable = (iconView instanceof ImageView)
                        && ((ImageView) iconView).getDrawable() == null;
                if (wasAppIcon || missingDrawable) {
                    if (wasAppIcon) {
                        HookValues.invoke(iconView, "setUseAppIcon", false);
                        clearGrayscaleTag(iconView);
                    }
                    HookValues.invokeNoArg(iconView, "updateDrawable");
                }
            }
            return iconView;
        }, statusBarIconView);

        // 4. Restore AOSP DarkIconDispatcher tinting for monochrome & near-white/near-black
        // smallIcons on light/dark status bars. ZTE stripped AOSP's `!isPreL ||` check from
        // StatusBarIconViewBinder, and ContrastColorUtil.isGrayscaleIcon returns false for
        // ScalingDrawableWrapper / InsetDrawable / LayerDrawable / oversized bitmaps / faintly
        // anti-aliased white icons, causing those native icons to disappear on light bars.
        session.hook(extension, "mfvDecideStatusBarNotifIconBeColorized", chain -> {
            boolean reportedGrayscale = Boolean.TRUE.equals(HookValues.arg(chain, 0));
            Object iconView = HookValues.arg(chain, 1);
            return shouldColorizeStatusBarIcon(iconView, reportedGrayscale);
        }, boolean.class, statusBarIconView);

        session.hook(extension, "mfvDecideStatusBarNotifIconColor",
                chain -> HookValues.arg(chain, 0),
                int.class);

        Class<?> iconViewAdapt = session.findOptionalClass(
                "com.zte.adapt.mifavor.statusbar.StatusBarIconViewAdapt");
        if (iconViewAdapt != null) {
            session.hook(iconViewAdapt, "shouldShelfIconNoColorize", chain -> Boolean.FALSE);
        }

        session.log("SYSTEMUI_NATIVE_NOTIFICATION_ICON_INSTALLED");
    }

    /**
     * Keep AOSP's native notification smallIcon in shade/heads-up/group headers instead of
     * ZTE's launcher icon or colored square badge, while preserving ZTE's icon sizing/margins.
     */
    private static void installShadeNativeNotificationIcon(HookSession session) {
        Class<?> wrapperModule = session.findOptionalClass(
                "com.zte.feature.notification.module.NotificationViewWrapperModule");
        Class<?> rowClass = session.findOptionalClass(
                "com.android.systemui.statusbar.notification.row.ExpandableNotificationRow");
        if (wrapperModule == null || rowClass == null) {
            session.missing("SYSTEMUI_SHADE_NATIVE_NOTIFICATION_ICON_UNAVAILABLE");
            return;
        }

        // Prevent Android 16's NotificationRowIconView from swapping smallIcon to launcher icon.
        Class<?> iconStyleProvider = session.findOptionalClass(
                "com.android.systemui.statusbar.notification.row.icon.NotificationIconStyleProviderImpl");
        if (iconStyleProvider != null) {
            session.hook(iconStyleProvider, "shouldShowAppIcon",
                    chain -> Boolean.FALSE, StatusBarNotification.class, Context.class);
        }

        Class<?> contrastUtilClass = session.findOptionalClass(
                "com.android.internal.util.ContrastColorUtil");

        session.hook(wrapperModule, "processAppIcon", chain -> {
            Object moduleObj = chain.getThisObject();
            Object rowObj = HookValues.arg(chain, 0);
            Object viewObj = HookValues.arg(chain, 1);
            boolean isHeaderView = Boolean.TRUE.equals(HookValues.arg(chain, 2));
            if (!(viewObj instanceof View)) {
                return null;
            }
            View container = (View) viewObj;
            View iconView = container.findViewById(android.R.id.icon);
            if (iconView == null) {
                return null;
            }
            iconView.setForceDarkAllowed(false);
            if (iconView.getBackground() != null) {
                iconView.setBackground(null);
            }
            iconView.setPadding(0, 0, 0, 0);

            if (iconView instanceof ImageView) {
                ImageView iv = (ImageView) iconView;
                if (iv.getScaleType() == ImageView.ScaleType.CENTER) {
                    iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
                }
                ensureShadeSmallIconLoaded(iv, rowObj);
                applyAdaptiveShadeIconTint(iv, container, rowObj, contrastUtilClass);
            }

            int iconSize = HookValues.readIntField(moduleObj, 0, "mHeaderIconSize");
            int iconMargin = HookValues.readIntField(moduleObj, 0, "mHeaderIconMargin");
            ViewGroup.LayoutParams lp = iconView.getLayoutParams();
            if (lp instanceof ViewGroup.MarginLayoutParams && iconSize > 0) {
                ViewGroup.MarginLayoutParams mlp = (ViewGroup.MarginLayoutParams) lp;
                mlp.width = iconSize;
                mlp.height = iconSize;
                Object tag = container.getTag();
                if (isHeaderView && mlp instanceof RelativeLayout.LayoutParams) {
                    ((RelativeLayout.LayoutParams) mlp).removeRule(RelativeLayout.CENTER_VERTICAL);
                    mlp.topMargin = iconMargin;
                    mlp.leftMargin = iconMargin;
                } else if (("base".equals(tag) || "headsUp".equals(tag))
                        && mlp instanceof FrameLayout.LayoutParams) {
                    ((FrameLayout.LayoutParams) mlp).gravity = Gravity.START | Gravity.TOP;
                    mlp.topMargin = iconMargin;
                    mlp.leftMargin = iconMargin;
                }
            }
            return null;
        }, rowClass, View.class, boolean.class, boolean.class);
        session.log("SYSTEMUI_SHADE_NATIVE_NOTIFICATION_ICON_INSTALLED");
    }

    /**
     * Ensure shade ImageView actually has a visible native smallIcon drawable loaded.
     * Recovers cases where NotificationRowIconView substituted mAppIcon, async icon loading
     * had not populated getDrawable() yet, or the bound drawable rendered zero visible pixels.
     */
    private static void ensureShadeSmallIconLoaded(ImageView iconView, Object rowObj) {
        Drawable current = iconView.getDrawable();
        boolean hadAppIcon = HookValues.readField(iconView, "mAppIcon") != null;
        if (hadAppIcon) {
            HookValues.writeField(iconView, null, "mAppIcon");
            current = null;
        }
        if (current != null && hasVisiblePixels(current)) {
            return;
        }
        StatusBarNotification sbn = extractStatusBarNotification(rowObj);
        if (sbn == null) {
            return;
        }
        Context ctx = iconView.getContext();
        if (ctx == null) {
            return;
        }
        Drawable loaded = null;
        try {
            Icon smallIcon = sbn.getNotification().getSmallIcon();
            if (smallIcon != null) {
                Object pkgCtxObj = HookValues.invoke(sbn, "getPackageContext", ctx);
                Context pkgCtx = pkgCtxObj instanceof Context ? (Context) pkgCtxObj : null;
                if (pkgCtx == null) {
                    try {
                        pkgCtx = ctx.createPackageContext(sbn.getPackageName(), 0);
                    } catch (Throwable ignored) {
                    }
                }
                loaded = smallIcon.loadDrawable(pkgCtx != null ? pkgCtx : ctx);
            }
        } catch (Throwable ignored) {
        }
        if (loaded == null || !hasVisiblePixels(loaded)) {
            try {
                loaded = ctx.getPackageManager().getApplicationIcon(sbn.getPackageName());
            } catch (Throwable ignored) {
            }
        }
        if (loaded != null) {
            clearGrayscaleTag(iconView);
            iconView.setImageDrawable(loaded);
        }
    }

    /**
     * Invert/adapt monochrome or low-contrast notification smallIcons so light/white icons
     * remain legible on light notification cards (and dark icons remain legible on dark cards),
     * while preserving vivid high-contrast brand colors, multi-color icons, and opaque graphics.
     */
    private static void applyAdaptiveShadeIconTint(
            ImageView iconView,
            View container,
            Object rowObj,
            Class<?> contrastUtilClass
    ) {
        Drawable drawable = iconView.getDrawable();
        if (drawable == null) {
            return;
        }
        // Clear any pre-applied template/ZTE color filter & stale grayscale tag before inspecting.
        clearGrayscaleTag(iconView);
        Drawable mutable = drawable.mutate();
        mutable.setColorFilter(null);
        iconView.setImageTintList(null);

        Context ctx = iconView.getContext();
        int cardBgColor = resolveNotificationCardBackground(container, ctx);
        boolean darkCard = isDarkColor(cardBgColor);

        IconVisualStats stats = analyzeDrawable(mutable, cardBgColor);
        if (stats.visibleCount == 0) {
            return;
        }
        // Never flatten an opaque square graphic that has internal detail into a solid color block.
        if (stats.isOpaquePicture()) {
            HookValues.invoke(iconView, "setOriginalIconColor", 1);
            return;
        }

        boolean isVector = unwrapDrawable(mutable) instanceof VectorDrawable;
        boolean contrastSaysGray = !isVector
                && isDrawableGrayscaleDirect(mutable, ctx, contrastUtilClass);
        boolean visuallyMonochrome = contrastSaysGray || stats.grayFraction >= 0.82f;
        boolean invisibleOnCard = stats.readableFraction < 0.25f;
        if (!visuallyMonochrome && !invisibleOnCard) {
            HookValues.invoke(iconView, "setOriginalIconColor", 1);
            return;
        }

        int invertedFg = resolveNotificationTitleColor(ctx, darkCard);
        int notifColor = extractNotificationAccentColor(rowObj);
        int finalTint = invertedFg;
        if (notifColor != 0 && notifColor != 1) {
            int opaqueAccent = 0xFF000000 | (notifColor & 0x00FFFFFF);
            float[] hsv = new float[3];
            Color.colorToHSV(opaqueAccent, hsv);
            // Keep vivid brand accent colors only when clearly saturated and readable against cardBg.
            if (hsv[1] >= 0.25f && contrastRatio(opaqueAccent, cardBgColor) >= 3.0d) {
                finalTint = opaqueAccent;
            }
        }

        HookValues.invoke(iconView, "setOriginalIconColor", finalTint);
        mutable.setColorFilter(finalTint, PorterDuff.Mode.SRC_IN);
        iconView.setImageTintMode(PorterDuff.Mode.SRC_IN);
        iconView.setImageTintList(ColorStateList.valueOf(finalTint));
    }

    private static boolean shouldColorizeStatusBarIcon(Object iconView, boolean reportedGrayscale) {
        if (!(iconView instanceof ImageView)) {
            return reportedGrayscale;
        }
        Drawable drawable = ((ImageView) iconView).getDrawable();
        if (drawable == null) {
            return true;
        }
        IconVisualStats stats = analyzeDrawable(drawable, 0xFFFFFFFF);
        if (stats.visibleCount == 0) {
            return true;
        }
        if (stats.isOpaquePicture()) {
            return false;
        }
        if (reportedGrayscale) {
            return true;
        }
        if (stats.grayFraction >= 0.82f) {
            return true;
        }
        // Transparent-background icons that are near-white or near-black vanish on light/dark
        // status bars if left untinted; let DarkIconDispatcher colorize them.
        return stats.avgLuminance >= 0.78d || stats.avgLuminance <= 0.16d;
    }

    private static boolean isDrawableGrayscaleDirect(
            Drawable drawable,
            Context ctx,
            Class<?> contrastUtilClass
    ) {
        Drawable unwrapped = unwrapDrawable(drawable);
        if (contrastUtilClass != null && ctx != null && unwrapped != null) {
            try {
                Object contrastUtil = HookValues.invokeStatic(
                        contrastUtilClass, "getInstance", ctx.getApplicationContext());
                if (contrastUtil != null) {
                    Object result = HookValues.invoke(contrastUtil, "isGrayscaleIcon", unwrapped);
                    if (result instanceof Boolean) {
                        return ((Boolean) result).booleanValue();
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return unwrapped instanceof VectorDrawable;
    }

    private static Drawable unwrapDrawable(Drawable drawable) {
        Drawable current = drawable;
        for (int depth = 0; depth < 4 && current instanceof DrawableWrapper; depth++) {
            Drawable inner = ((DrawableWrapper) current).getDrawable();
            if (inner == null) {
                break;
            }
            current = inner;
        }
        return current;
    }

    private static void clearGrayscaleTag(Object viewObj) {
        if (!(viewObj instanceof View)) {
            return;
        }
        View view = (View) viewObj;
        Context ctx = view.getContext();
        if (ctx == null) {
            return;
        }
        try {
            int tagId = ctx.getResources().getIdentifier(
                    "icon_is_grayscale", "id", "com.android.systemui");
            if (tagId != 0) {
                view.setTag(tagId, null);
            }
        } catch (Throwable ignored) {
        }
    }

    private static boolean hasVisiblePixels(Drawable drawable) {
        return analyzeDrawable(drawable, 0xFFFFFFFF).visibleCount > 0;
    }

    private static final class IconVisualStats {
        final int visibleCount;
        final float transparentFraction;
        final float grayFraction;
        final float readableFraction;
        final double avgLuminance;
        final double minLuminance;
        final double maxLuminance;

        IconVisualStats(
                int visibleCount,
                float transparentFraction,
                float grayFraction,
                float readableFraction,
                double avgLuminance,
                double minLuminance,
                double maxLuminance
        ) {
            this.visibleCount = visibleCount;
            this.transparentFraction = transparentFraction;
            this.grayFraction = grayFraction;
            this.readableFraction = readableFraction;
            this.avgLuminance = avgLuminance;
            this.minLuminance = minLuminance;
            this.maxLuminance = maxLuminance;
        }

        boolean isOpaquePicture() {
            return transparentFraction < 0.03f && (maxLuminance - minLuminance) >= 0.20d;
        }
    }

    private static IconVisualStats analyzeDrawable(Drawable drawable, int bgColor) {
        final int size = 24;
        final int total = size * size;
        Bitmap sample = null;
        Bitmap swCopy = null;
        Rect savedBounds = null;
        try {
            sample = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(sample);
            Drawable unwrapped = unwrapDrawable(drawable);
            if (unwrapped instanceof BitmapDrawable) {
                Bitmap bm = ((BitmapDrawable) unwrapped).getBitmap();
                if (bm != null && !bm.isRecycled()) {
                    Bitmap src = bm;
                    if (bm.getConfig() == Bitmap.Config.HARDWARE) {
                        swCopy = bm.copy(Bitmap.Config.ARGB_8888, false);
                        src = swCopy;
                    }
                    if (src != null) {
                        canvas.drawBitmap(src, null, new Rect(0, 0, size, size), null);
                    }
                }
            } else {
                savedBounds = drawable.copyBounds();
                drawable.setBounds(0, 0, size, size);
                drawable.draw(canvas);
            }

            int[] pixels = new int[total];
            sample.getPixels(pixels, 0, size, 0, 0, size, size);

            int visible = 0;
            int transparent = 0;
            int gray = 0;
            int readable = 0;
            double lumSum = 0.0d;
            double minLum = 1.0d;
            double maxLum = 0.0d;
            double bgLum = relativeLuminance(bgColor);

            for (int pixel : pixels) {
                int a = Color.alpha(pixel);
                if (a < 220) {
                    transparent++;
                }
                if (a < 40) {
                    continue;
                }
                visible++;
                int r = Color.red(pixel);
                int g = Color.green(pixel);
                int b = Color.blue(pixel);
                int maxCh = Math.max(r, Math.max(g, b));
                int minCh = Math.min(r, Math.min(g, b));
                if (maxCh - minCh <= 32) {
                    gray++;
                }
                double lum = relativeLuminance(pixel);
                lumSum += lum;
                if (lum < minLum) {
                    minLum = lum;
                }
                if (lum > maxLum) {
                    maxLum = lum;
                }
                double lighter = Math.max(lum, bgLum);
                double darker = Math.min(lum, bgLum);
                if (((lighter + 0.05d) / (darker + 0.05d)) >= 2.2d) {
                    readable++;
                }
            }

            if (visible == 0) {
                return new IconVisualStats(0, 1.0f, 1.0f, 0.0f, 1.0d, 1.0d, 1.0d);
            }
            return new IconVisualStats(
                    visible,
                    transparent / (float) total,
                    gray / (float) visible,
                    readable / (float) visible,
                    lumSum / visible,
                    minLum,
                    maxLum
            );
        } catch (Throwable ignored) {
            return new IconVisualStats(total, 0.5f, 1.0f, 0.0f, 1.0d, 1.0d, 1.0d);
        } finally {
            if (savedBounds != null) {
                try {
                    drawable.setBounds(savedBounds);
                } catch (Throwable ignored) {
                }
            }
            if (swCopy != null && !swCopy.isRecycled()) {
                swCopy.recycle();
            }
            if (sample != null && !sample.isRecycled()) {
                sample.recycle();
            }
        }
    }

    private static StatusBarNotification extractStatusBarNotification(Object rowObj) {
        if (rowObj == null) {
            return null;
        }
        try {
            Object entry = HookValues.invokeNoArg(rowObj, "getEntry");
            if (entry == null) {
                entry = HookValues.invokeNoArg(rowObj, "getEntryLegacy");
            }
            Object sbn = entry != null ? HookValues.invokeNoArg(entry, "getSbn") : null;
            if (sbn == null) {
                Object adapter = HookValues.invokeNoArg(rowObj, "getEntryAdapter");
                sbn = adapter != null ? HookValues.invokeNoArg(adapter, "getSbn") : null;
            }
            return sbn instanceof StatusBarNotification ? (StatusBarNotification) sbn : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static int resolveNotificationCardBackground(View container, Context ctx) {
        if (container != null && container.getBackground() instanceof ColorDrawable) {
            int color = ((ColorDrawable) container.getBackground()).getColor();
            if (Color.alpha(color) >= 128) {
                return 0xFF000000 | (color & 0x00FFFFFF);
            }
        }
        boolean nightMode = ctx != null
                && (ctx.getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        return nightMode ? 0xFF1F1F1F : 0xFFF5F7F7;
    }

    private static int resolveNotificationTitleColor(Context ctx, boolean darkCard) {
        if (ctx != null) {
            try {
                int colorId = ctx.getResources().getIdentifier(
                        "mifavor_notification_title_color", "color", ctx.getPackageName());
                if (colorId == 0) {
                    colorId = ctx.getResources().getIdentifier(
                            "mifavor_notification_title_color", "color", "com.android.systemui");
                }
                if (colorId != 0) {
                    int resolved = ctx.getColor(colorId);
                    boolean resolvedDark = isDarkColor(resolved);
                    // Only trust theme color if it actually contrasts with the detected card bg.
                    if (resolvedDark != darkCard) {
                        return 0xFF000000 | (resolved & 0x00FFFFFF);
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return darkCard ? 0xFFF2F2F2 : 0xFF1F1F1F;
    }

    private static int extractNotificationAccentColor(Object rowObj) {
        if (rowObj == null) {
            return 0;
        }
        try {
            Object entry = HookValues.invokeNoArg(rowObj, "getEntry");
            Object sbn = entry != null ? HookValues.invokeNoArg(entry, "getSbn") : null;
            Object notif = sbn != null ? HookValues.invokeNoArg(sbn, "getNotification") : null;
            if (notif instanceof android.app.Notification) {
                return ((android.app.Notification) notif).color;
            }
        } catch (Throwable ignored) {
        }
        return 0;
    }

    private static boolean isDarkColor(int color) {
        return relativeLuminance(color) < 0.45d;
    }

    private static double contrastRatio(int colorA, int colorB) {
        double l1 = relativeLuminance(colorA);
        double l2 = relativeLuminance(colorB);
        double lighter = Math.max(l1, l2);
        double darker = Math.min(l1, l2);
        return (lighter + 0.05d) / (darker + 0.05d);
    }

    private static double relativeLuminance(int color) {
        double r = linearizeChannel(Color.red(color) / 255.0d);
        double g = linearizeChannel(Color.green(color) / 255.0d);
        double b = linearizeChannel(Color.blue(color) / 255.0d);
        return 0.2126d * r + 0.7152d * g + 0.0722d * b;
    }

    private static double linearizeChannel(double c) {
        return c <= 0.03928d ? c / 12.92d : Math.pow((c + 0.055d) / 1.055d, 2.4d);
    }

    /**
     * Restore Android's native Material Design UMO media player (R.layout.media_session_view,
     * SquigglyProgress, dynamic Material You ColorScheme, morphing Play/Pause containers,
     * ripples & loading shimmer) while keeping ZTE's MediaPageIndicator frame & Live Island safe.
     */
    private static void installMaterialMediaPlayer(HookSession session) {
        int hooked = 0;

        // 1. AOSP Material You card layout & expanded ConstraintSet.
        // Intentionally do NOT hook MediaCarouselControllerAdapt.getMediaCarouselLayout:
        // MediaCarouselController expects ZTE's com.zte.qs.MediaPageIndicator and crashes
        // with ClassCastException if AOSP's media_carousel layout is inflated.
        Class<?> viewHolderAdapt = session.findOptionalClass(
                "com.zte.adapt.mifavor.media.MediaViewHolderAdapt");
        if (viewHolderAdapt != null) {
            session.hook(viewHolderAdapt, "getMediaSession",
                    chain -> HookValues.arg(chain, 0), int.class);
            hooked++;
        }

        Class<?> viewControllerAdapt = session.findOptionalClass(
                "com.zte.adapt.mifavor.media.MediaViewControllerAdapt");
        if (viewControllerAdapt != null) {
            session.hook(viewControllerAdapt, "getExpandedMediaSession",
                    chain -> HookValues.arg(chain, 0), int.class);
            hooked++;
        }

        // 2. Restore SquigglyProgress, output-switcher chip, scrubbing timestamps,
        // long-press guts, ripples/turbulence animations, and proper action button tinting.
        Class<?> panelAdapt = session.findOptionalClass(
                "com.zte.adapt.mifavor.media.MediaControlPanelAdapt");
        Class<?> mediaViewHolder = session.findOptionalClass(
                "com.android.systemui.media.controls.ui.view.MediaViewHolder");
        Class<?> seekBarViewModel = session.findOptionalClass(
                "com.android.systemui.media.controls.ui.viewmodel.SeekBarViewModel");
        Class<?> scrubbingListener = session.findOptionalClass(
                "com.android.systemui.media.controls.ui.viewmodel.SeekBarViewModel$ScrubbingChangeListener");
        if (panelAdapt != null) {
            if (mediaViewHolder != null) {
                session.hook(panelAdapt, "setSeekBarDrawable", chain -> null, mediaViewHolder);
                session.hook(panelAdapt, "hideUnusedButton", chain -> null, mediaViewHolder);
            }
            if (seekBarViewModel != null && scrubbingListener != null) {
                session.hook(panelAdapt, "attachPlayer", chain -> null,
                        seekBarViewModel, scrubbingListener);
            }
            session.hook(panelAdapt, "setIconViewDrawable", chain -> null, ImageView.class);
            session.hook(panelAdapt, "bindScrubbingTime", chain -> null,
                    TextView.class, TextView.class);
            session.hook(panelAdapt, "shouldDisableLongClick", chain -> Boolean.FALSE);
            session.hook(panelAdapt, "shouldBlockOriginalAnimation", chain -> Boolean.FALSE);
            hooked++;
        }

        // 3. Restore Material You dynamic album-art ColorSchemeTransition colors.
        Class<?> colorSchemeAdapt = session.findOptionalClass(
                "com.zte.adapt.mifavor.media.ColorSchemeTransitionAdapt");
        if (colorSchemeAdapt != null) {
            session.hook(colorSchemeAdapt, "getPlayPauseIconBg",
                    chain -> HookValues.arg(chain, 0), ColorStateList.class);
            session.hook(colorSchemeAdapt, "forceSetPlayPauseIconColor",
                    chain -> HookValues.arg(chain, 0), ColorStateList.class);
            session.hook(colorSchemeAdapt, "getMediaSessionIconColor",
                    chain -> HookValues.arg(chain, 0), ColorStateList.class);
            session.hook(colorSchemeAdapt, "forceNotSetBgColor", chain -> Boolean.FALSE);
            hooked++;
        }

        // 4. Restore SeekBar side padding.
        Class<?> seekBarAdapt = session.findOptionalClass(
                "com.zte.adapt.mifavor.media.SeekBarObserverAdapt");
        if (seekBarAdapt != null) {
            session.hook(seekBarAdapt, "getSidePadding",
                    chain -> HookValues.arg(chain, 0), int.class);
            hooked++;
        }

        // 5. Restore AOSP morphing Play/Pause icons & container drawables in MediaActionsKt
        // (ZTE directly patched getStandardAction without a ClassAdaptor).
        Class<?> mediaActionsKt = session.findOptionalClass(
                "com.android.systemui.media.controls.domain.pipeline.MediaActionsKt");
        Class<?> mediaActionClass = session.findOptionalClass(
                "com.android.systemui.media.controls.shared.model.MediaAction");
        if (mediaActionsKt != null && mediaActionClass != null) {
            final Constructor<?> mediaActionCtor = findMediaActionConstructor(mediaActionClass);
            if (mediaActionCtor != null) {
                session.hook(mediaActionsKt, "getStandardAction", chain -> {
                    Object original = chain.proceed();
                    if (original == null) {
                        return null;
                    }
                    Object ctxObj = HookValues.arg(chain, 0);
                    long action = HookValues.longArg(chain, 3, 0L);
                    if (!(ctxObj instanceof Context) || (action != 4L && action != 2L)) {
                        return original;
                    }
                    Context ctx = (Context) ctxObj;
                    String iconName = (action == 4L) ? "ic_media_play" : "ic_media_pause";
                    String containerName = (action == 4L)
                            ? "ic_media_play_container" : "ic_media_pause_container";
                    int iconId = resolveDrawableId(ctx, iconName);
                    int containerId = resolveDrawableId(ctx, containerName);
                    if (iconId == 0 || containerId == 0) {
                        return original;
                    }
                    try {
                        Drawable icon = ctx.getDrawable(iconId);
                        Drawable bg = ctx.getDrawable(containerId);
                        Object runnable = HookValues.invokeNoArg(original, "getAction");
                        Object desc = HookValues.invokeNoArg(original, "getContentDescription");
                        return mediaActionCtor.newInstance(
                                icon, runnable, desc, bg, Integer.valueOf(iconId));
                    } catch (Throwable ignored) {
                        return original;
                    }
                }, Context.class, MediaController.class, long.class, long.class);
                hooked++;
            }
        }

        // 6. Restore AOSP Prev/Next icons in MediaControlDrawables.
        Class<?> mediaDrawables = session.findOptionalClass(
                "com.android.systemui.media.controls.shared.MediaControlDrawables");
        if (mediaDrawables != null) {
            session.hook(mediaDrawables, "getNextIcon", chain -> {
                Object ctxObj = HookValues.arg(chain, 0);
                if (ctxObj instanceof Context) {
                    int id = resolveDrawableId((Context) ctxObj, "ic_media_next");
                    if (id != 0) {
                        return ((Context) ctxObj).getDrawable(id);
                    }
                }
                return chain.proceed();
            }, Context.class);
            session.hook(mediaDrawables, "getPrevIcon", chain -> {
                Object ctxObj = HookValues.arg(chain, 0);
                if (ctxObj instanceof Context) {
                    int id = resolveDrawableId((Context) ctxObj, "ic_media_prev");
                    if (id != 0) {
                        return ((Context) ctxObj).getDrawable(id);
                    }
                }
                return chain.proceed();
            }, Context.class);
            hooked++;
        }

        // 7. Restore resume/media3 icon & background hooks, and disable ZTE's custom
        // NotificationMediaPanel overlay (Live Island uses a separate sibling call and stays intact).
        Class<?> mediaFeature = session.findOptionalClass(
                "com.zte.feature.notification.MediaNotificationFeature");
        if (mediaFeature != null) {
            session.hook(mediaFeature, "forceNotSetBg",
                    chain -> HookValues.arg(chain, 0), Drawable.class);
            session.hook(mediaFeature, "getZtePlayIcon",
                    chain -> HookValues.arg(chain, 0), int.class);
            session.hook(mediaFeature, "getZtePauseIcon",
                    chain -> HookValues.arg(chain, 0), int.class);
            Class<?> mediaDataClass = session.findOptionalClass(
                    "com.android.systemui.media.controls.shared.model.MediaData");
            if (mediaDataClass != null) {
                session.hook(mediaFeature, "bindPlayer", chain -> null,
                        mediaDataClass, String.class);
            }
            session.hook(mediaFeature, "removePlayer", chain -> null, String.class);
            hooked++;
        }

        // 8. Unhide AOSP's MediaContainerView under ZTE_FEATURE_LIVE_ISLAND_FULL_SCREEN
        // and skip inflating ZTE's duplicate NotificationMediaPanel into NSSL.
        Class<?> keyguardMediaAdapt = session.findOptionalClass(
                "com.zte.adapt.mifavor.media.KeyguardMediaControllerAdapt");
        if (keyguardMediaAdapt != null) {
            session.hook(keyguardMediaAdapt, "getVisibility",
                    chain -> HookValues.arg(chain, 0), boolean.class);
            hooked++;
        }

        Class<?> nsslAdapt = session.findOptionalClass(
                "com.zte.adapt.mifavor.notification.NotificationStackScrollLayoutAdapt");
        if (nsslAdapt != null) {
            session.hook(nsslAdapt, "inflateNotificationMediaPanel", chain -> null);
            hooked++;
        }

        // 9. Enable Android 13+ MediaSession semantic actions for legacy music apps
        // (e.g. QQ Music / NetEase Cloud Music targeting API < 33) whenever their
        // PlaybackState publishes standard play/pause/prev/next actions. Without this,
        // AOSP hides the Material You Play/Pause button and squishes the squiggly SeekBar
        // into a tiny stub next to 5 legacy notification buttons.
        Class<?> mediaFlags = session.findOptionalClass(
                "com.android.systemui.media.controls.util.MediaFlags");
        if (mediaFlags != null) {
            session.hook(mediaFlags, "areMediaSessionActionsEnabled",
                    chain -> Boolean.TRUE, String.class, UserHandle.class);
            hooked++;
        }
        if (mediaActionsKt != null) {
            final long standardMask = PlaybackState.ACTION_PLAY
                    | PlaybackState.ACTION_PAUSE
                    | PlaybackState.ACTION_PLAY_PAUSE
                    | PlaybackState.ACTION_SKIP_TO_PREVIOUS
                    | PlaybackState.ACTION_SKIP_TO_NEXT;
            session.hook(mediaActionsKt, "createActionsFromState", chain -> {
                Object ctrlObj = HookValues.arg(chain, 2);
                if (ctrlObj instanceof MediaController) {
                    PlaybackState state = ((MediaController) ctrlObj).getPlaybackState();
                    if (state == null || (state.getActions() & standardMask) == 0L) {
                        return null;
                    }
                }
                return chain.proceed();
            }, Context.class, String.class, MediaController.class);
            hooked++;
        }

        // 10. Guarantee SquigglyProgress is active and animating on the AOSP card SeekBar
        // even if Live Island detaches and flips SeekBarViewModel.listening to false.
        Class<?> squigglyClass = session.findOptionalClass(
                "com.android.systemui.media.controls.ui.drawable.SquigglyProgress");
        Class<?> seekBarObserver = session.findOptionalClass(
                "com.android.systemui.media.controls.ui.binder.SeekBarObserver");
        Class<?> progressClass = session.findOptionalClass(
                "com.android.systemui.media.controls.ui.viewmodel.SeekBarViewModel$Progress");
        if (squigglyClass != null && seekBarObserver != null && progressClass != null) {
            session.hook(seekBarObserver, "onChanged", chain -> {
                Object res = chain.proceed();
                Object observerObj = chain.getThisObject();
                Object progressObj = HookValues.arg(chain, 0);
                if (observerObj == null || progressObj == null) {
                    return res;
                }
                Object holderObj = HookValues.readField(observerObj, "holder");
                Object seekBarObj = holderObj != null ? HookValues.invokeNoArg(holderObj, "getSeekBar") : null;
                if (seekBarObj instanceof SeekBar) {
                    SeekBar seekBar = (SeekBar) seekBarObj;
                    Drawable squiggly = ensureSquigglyProgress(seekBar, squigglyClass, null, true);
                    if (squiggly != null) {
                        boolean enabled = HookValues.invokeBoolean(progressObj, "getEnabled");
                        boolean playing = HookValues.invokeBoolean(progressObj, "getPlaying");
                        boolean scrubbing = HookValues.invokeBoolean(progressObj, "getScrubbing");
                        boolean seekAvailable = HookValues.invokeBoolean(progressObj, "getSeekAvailable");
                        boolean listening = HookValues.invokeBoolean(progressObj, "getListening");
                        boolean animEnabled = HookValues.readBooleanField(observerObj, true, "animationEnabled");
                        boolean visible = seekBar.isAttachedToWindow()
                                && seekBar.getWindowVisibility() == View.VISIBLE;
                        boolean animate = enabled && playing && !scrubbing && animEnabled
                                && (listening || visible);
                        HookValues.invoke(squiggly, "setAnimate", animate);
                        HookValues.invoke(squiggly, "setTransitionEnabled", !seekAvailable);
                    }
                }
                return res;
            }, progressClass);
            hooked++;
        }

        // 11. Apply SquigglyProgress to ZTE's Live Island expanded media panels as well.
        if (squigglyClass != null && progressClass != null) {
            String[] islandObservers = new String[]{
                    "com.zte.feature.dynamicisland.MediaPanelIslandFullScreen$SeekBarObserver",
                    "com.zte.feature.dynamicisland.islands.MediaPanelIsland$SeekBarObserver",
            };
            for (String observerName : islandObservers) {
                Class<?> islandObs = session.findOptionalClass(observerName);
                if (islandObs != null) {
                    session.hook(islandObs, "onChanged", chain -> {
                        Object res = chain.proceed();
                        Object obsObj = chain.getThisObject();
                        Object progressObj = HookValues.arg(chain, 0);
                        if (obsObj == null || progressObj == null) {
                            return res;
                        }
                        Object panelObj = HookValues.readField(obsObj, "mediaPanelIsland", "mMediaPanelIsland");
                        if (panelObj instanceof View) {
                            View panelView = (View) panelObj;
                            int id = resolveViewId(panelView.getContext(), "media_seek_bar");
                            View sbView = id != 0 ? panelView.findViewById(id) : null;
                            if (sbView instanceof SeekBar) {
                                SeekBar seekBar = (SeekBar) sbView;
                                Drawable squiggly = ensureSquigglyProgress(
                                        seekBar, squigglyClass, Integer.valueOf(Color.WHITE), false);
                                if (squiggly != null) {
                                    boolean enabled = HookValues.invokeBoolean(progressObj, "getEnabled");
                                    boolean playing = HookValues.invokeBoolean(progressObj, "getPlaying");
                                    boolean scrubbing = HookValues.invokeBoolean(progressObj, "getScrubbing");
                                    boolean seekAvailable = HookValues.invokeBoolean(progressObj, "getSeekAvailable");
                                    boolean visible = seekBar.isAttachedToWindow()
                                            && seekBar.getWindowVisibility() == View.VISIBLE;
                                    HookValues.invoke(squiggly, "setAnimate",
                                            enabled && playing && !scrubbing && visible);
                                    HookValues.invoke(squiggly, "setTransitionEnabled", !seekAvailable);
                                }
                            }
                        }
                        return res;
                    }, progressClass);
                    hooked++;
                }
            }
        }

        // 12. Apply SquigglyProgress to Control Center's expanded MediaDevicePanel SeekBar.
        Class<?> mediaDevicePanel = session.findOptionalClass(
                "com.zte.controlcenter.view.MediaDevicePanel");
        if (squigglyClass != null && mediaDevicePanel != null) {
            session.hookAny(mediaDevicePanel, new String[]{
                    "onFinishInflate", "updatePlayPauseState", "updateProgressTime",
                    "setColors", "onDetachedFromWindow"
            }, chain -> {
                Object res = chain.proceed();
                Object panelObj = chain.getThisObject();
                if (!(panelObj instanceof View)) {
                    return res;
                }
                Object sbObj = HookValues.readField(panelObj, "mProgressSeekBar");
                if (!(sbObj instanceof SeekBar)) {
                    return res;
                }
                SeekBar seekBar = (SeekBar) sbObj;
                String methodName = chain.getExecutable().getName();
                HookValues.runOnMain(seekBar, () -> {
                    if ("onDetachedFromWindow".equals(methodName)) {
                        Drawable cur = seekBar.getProgressDrawable();
                        if (squigglyClass.isInstance(cur)) {
                            HookValues.invoke(cur, "setAnimate", false);
                        }
                        return;
                    }
                    int tintColor = Color.WHITE;
                    Object titleObj = HookValues.readField(panelObj, "mTitle");
                    if (titleObj instanceof TextView) {
                        tintColor = ((TextView) titleObj).getCurrentTextColor();
                    }
                    Drawable squiggly = ensureSquigglyProgress(
                            seekBar, squigglyClass, Integer.valueOf(tintColor), false);
                    if (squiggly != null) {
                        boolean playing = HookValues.readBooleanField(panelObj, false, "mIsPlaying");
                        boolean isDefault = HookValues.readBooleanField(panelObj, false, "mIsCurrentShowDefault");
                        boolean visible = seekBar.isAttachedToWindow()
                                && seekBar.getWindowVisibility() == View.VISIBLE;
                        HookValues.invoke(squiggly, "setAnimate", playing && !isDefault && visible);
                        HookValues.invoke(squiggly, "setTransitionEnabled", false);
                    }
                });
                return res;
            });
            hooked++;
        }

        // 13. Eliminate black corner wedges on the AOSP media card caused by ZTE setting
        // notification_corner_radius=12dp on TransitionLayout/MediaContainerView (with a dark
        // theme backgroundTint from style/MediaPlayer) while qs_media_outline_album_bg hardcodes
        // a 16dp clip radius on album_art. Align all layers cleanly to notification_corner_radius.
        Class<?> viewHolderCompanion = session.findOptionalClass(
                "com.android.systemui.media.controls.ui.view.MediaViewHolder$Companion");
        if (viewHolderCompanion != null) {
            session.hook(viewHolderCompanion, "create", chain -> {
                Object holder = chain.proceed();
                fixMediaCardCorners(holder);
                return holder;
            }, LayoutInflater.class, ViewGroup.class);
            hooked++;
        }
        Class<?> mediaControlPanel = session.findOptionalClass(
                "com.android.systemui.media.controls.ui.controller.MediaControlPanel");
        if (mediaControlPanel != null && mediaViewHolder != null) {
            session.hook(mediaControlPanel, "attachPlayer", chain -> {
                Object res = chain.proceed();
                fixMediaCardCorners(HookValues.arg(chain, 0));
                return res;
            }, mediaViewHolder);
            hooked++;
        }

        if (hooked == 0) {
            session.missing("SYSTEMUI_MATERIAL_MEDIA_PLAYER_UNAVAILABLE");
        } else {
            session.log("SYSTEMUI_MATERIAL_MEDIA_PLAYER_INSTALLED parts=" + hooked);
        }
    }

    private static void fixMediaCardCorners(Object mediaViewHolder) {
        if (mediaViewHolder == null) {
            return;
        }
        Object playerObj = HookValues.invokeNoArg(mediaViewHolder, "getPlayer");
        Object albumObj = HookValues.invokeNoArg(mediaViewHolder, "getAlbumView");
        if (!(playerObj instanceof View)) {
            return;
        }
        View player = (View) playerObj;
        Context ctx = player.getContext();
        final float radius = resolveNotificationCornerRadius(ctx);
        final ViewOutlineProvider roundOutline = new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                if (outline != null) {
                    outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), radius);
                }
            }
        };

        // Clear style/MediaPlayer's dark backgroundTint on TransitionLayout and use an exact
        // notification_corner_radius outline clip with no dark backing rectangle.
        player.setBackgroundTintList(null);
        player.setBackground(null);
        player.setOutlineProvider(roundOutline);
        player.setClipToOutline(true);

        // Replace album_art's 16dp qs_media_outline_album_bg with a matching corner radius
        // background so album art fills the entire card cleanly without black corner wedges,
        // while still letting ColorSchemeTransition tint the fallback background when no art exists.
        if (albumObj instanceof ImageView) {
            ImageView albumView = (ImageView) albumObj;
            GradientDrawable albumBg = new GradientDrawable();
            albumBg.setShape(GradientDrawable.RECTANGLE);
            albumBg.setColor(Color.WHITE);
            albumBg.setCornerRadius(radius);
            albumView.setBackground(albumBg);
            albumView.setOutlineProvider(roundOutline);
            albumView.setClipToOutline(true);
        }

        String[] effectGetters = new String[]{
                "getMultiRippleView", "getTurbulenceNoiseView", "getLoadingEffectView"
        };
        for (String getter : effectGetters) {
            Object effectObj = HookValues.invokeNoArg(mediaViewHolder, getter);
            if (effectObj instanceof View) {
                View effectView = (View) effectObj;
                effectView.setBackgroundTintList(null);
                effectView.setBackground(null);
                effectView.setOutlineProvider(roundOutline);
                effectView.setClipToOutline(true);
            }
        }
    }

    private static float resolveNotificationCornerRadius(Context ctx) {
        if (ctx != null) {
            try {
                int dimenId = ctx.getResources().getIdentifier(
                        "notification_corner_radius", "dimen", ctx.getPackageName());
                if (dimenId == 0) {
                    dimenId = ctx.getResources().getIdentifier(
                            "notification_corner_radius", "dimen", "com.android.systemui");
                }
                if (dimenId != 0) {
                    int px = ctx.getResources().getDimensionPixelSize(dimenId);
                    if (px > 0) {
                        return px;
                    }
                }
            } catch (Throwable ignored) {
            }
            return 12.0f * ctx.getResources().getDisplayMetrics().density;
        }
        return 36.0f;
    }

    private static Drawable ensureSquigglyProgress(
            SeekBar seekBar,
            Class<?> squigglyClass,
            Integer explicitTint,
            boolean restoreAospThumb
    ) {
        if (seekBar == null || squigglyClass == null) {
            return null;
        }
        Context ctx = seekBar.getContext();
        float density = ctx != null ? ctx.getResources().getDisplayMetrics().density : 3.0f;
        Drawable current = seekBar.getProgressDrawable();
        Drawable squiggly = squigglyClass.isInstance(current) ? current : null;
        boolean newlyApplied = false;
        if (squiggly == null) {
            try {
                Constructor<?> ctor = squigglyClass.getDeclaredConstructor();
                ctor.setAccessible(true);
                Object instance = ctor.newInstance();
                if (instance instanceof Drawable) {
                    squiggly = (Drawable) instance;
                    seekBar.setProgressDrawable(squiggly);
                    newlyApplied = true;
                }
            } catch (Throwable ignored) {
                return null;
            }
        }
        if (squiggly == null) {
            return null;
        }

        seekBar.setSplitTrack(false);
        if (restoreAospThumb && newlyApplied && ctx != null) {
            int thumbId = resolveDrawableId(ctx, "media_seekbar_thumb");
            if (thumbId != 0) {
                try {
                    seekBar.setThumb(ctx.getDrawable(thumbId));
                } catch (Throwable ignored) {
                }
            }
        }

        // Clear, unmistakable Material Design squiggly wave proportions.
        float waveLength = 20.0f * density;
        float amplitude = 2.2f * density;
        float phaseSpeed = 8.0f * density;
        float strokeWidth = 2.2f * density;
        HookValues.invoke(squiggly, "setWaveLength", waveLength);
        HookValues.invoke(squiggly, "setLineAmplitude", amplitude);
        HookValues.invoke(squiggly, "setPhaseSpeed", phaseSpeed);
        HookValues.invoke(squiggly, "setStrokeWidth", strokeWidth);

        if (explicitTint != null) {
            squiggly.setTint(explicitTint.intValue());
        } else if (newlyApplied) {
            ColorStateList tint = seekBar.getProgressTintList();
            if (tint != null) {
                squiggly.setTintList(tint);
            } else {
                squiggly.setTint(Color.WHITE);
            }
        }
        if (newlyApplied) {
            int max = seekBar.getMax();
            if (max > 0) {
                int level = (int) Math.round((seekBar.getProgress() * 10000.0) / max);
                squiggly.setLevel(Math.max(0, Math.min(10000, level)));
            }
            seekBar.invalidate();
        }
        return squiggly;
    }

    private static int resolveViewId(Context ctx, String name) {
        if (ctx == null || name == null) {
            return 0;
        }
        try {
            int id = ctx.getResources().getIdentifier(name, "id", ctx.getPackageName());
            if (id != 0) {
                return id;
            }
            return ctx.getResources().getIdentifier(name, "id", "com.android.systemui");
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static Constructor<?> findMediaActionConstructor(Class<?> mediaActionClass) {
        try {
            Constructor<?> ctor = mediaActionClass.getDeclaredConstructor(
                    Drawable.class, Runnable.class, CharSequence.class,
                    Drawable.class, Integer.class);
            ctor.setAccessible(true);
            return ctor;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static int resolveDrawableId(Context ctx, String name) {
        if (ctx == null || name == null) {
            return 0;
        }
        try {
            int id = ctx.getResources().getIdentifier(name, "drawable", ctx.getPackageName());
            if (id != 0) {
                return id;
            }
            return ctx.getResources().getIdentifier(name, "drawable", "com.android.systemui");
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static Typeface sCachedTypeface = null;
    private static String sCachedFontKey = "";

    private static Context getAnyContext() {
        try {
            Class<?> atCls = Class.forName("android.app.ActivityThread");
            Method m = atCls.getMethod("currentApplication");
            Object app = m.invoke(null);
            if (app instanceof Context) {
                return ((Context) app).getApplicationContext();
            }
        } catch (Throwable ignored) {}
        try {
            Class<?> appTools = Class.forName("com.zte.tools.AppTools");
            Method m = appTools.getMethod("getAppContext");
            Object ctx = m.invoke(null);
            if (ctx instanceof Context) {
                return ((Context) ctx).getApplicationContext();
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static void installLockScreenClockFont(HookSession session) {
        session.logSmali("Lcom/android/systemui/lockscreen/CustomClockFont;", "INIT: Registering lockscreen clock font hooks");

        // 1. Hook TextView.setTypeface. AOD is excluded by the view
        // classifier below, so its original typeface and size remain intact.
        session.hook(TextView.class, "setTypeface", chain -> {
            Object view = chain.getThisObject();
            ModuleConfig cfg = session.config();
            if (!cfg.getBoolean("lockscreen_custom_font_switch", false)) {
                return chain.proceed();
            }
            if (isLockScreenClockOrDateView(view)) {
                Context ctx = ((View) view).getContext();
                Typeface customTf = getLockscreenTypeface(ctx, session, cfg);
                if (customTf != null) {
                    Object[] args = chain.getArgs().toArray();
                    args[0] = customTf;
                    return chain.proceed(args);
                }
            }
            return chain.proceed();
        }, Typeface.class);

        session.hook(TextView.class, "setTypeface", chain -> {
            Object view = chain.getThisObject();
            ModuleConfig cfg = session.config();
            if (!cfg.getBoolean("lockscreen_custom_font_switch", false)) {
                return chain.proceed();
            }
            if (isLockScreenClockOrDateView(view)) {
                Context ctx = ((View) view).getContext();
                Typeface customTf = getLockscreenTypeface(ctx, session, cfg);
                if (customTf != null) {
                    Object[] args = chain.getArgs().toArray();
                    args[0] = customTf;
                    return chain.proceed(args);
                }
            }
            return chain.proceed();
        }, Typeface.class, int.class);

        // OEM clock layouts frequently restore their original text size after
        // applying a style. Re-apply the configured pixel size after that call.
        session.hook(TextView.class, "setTextSize", chain -> {
            Object view = chain.getThisObject();
            ModuleConfig cfg = session.config();
            boolean isDate = isLockScreenDateView(view);
            if ((!isDate && Boolean.TRUE.equals(FONT_SIZE_GUARD.get()))
                    || (isDate && Boolean.TRUE.equals(DATE_SIZE_GUARD.get()))
                    || !cfg.getBoolean("lockscreen_custom_font_switch", false)
                    || (!isDate && !isLockScreenClockView(view))
                    || !(view instanceof TextView)) {
                return chain.proceed();
            }
            Object result = chain.proceed();
            if (isDate) {
                applyConfiguredDateSize((TextView) view, cfg);
            } else {
                applyConfiguredTextSize((TextView) view, cfg);
            }
            return result;
        }, int.class, float.class);

        session.hook(TextView.class, "setTextSize", chain -> {
            Object view = chain.getThisObject();
            ModuleConfig cfg = session.config();
            if (!(view instanceof TextView)
                    || !cfg.getBoolean("lockscreen_custom_font_switch", false)
                    || !isLockScreenClockOrDateView(view)
                    || isSizeGuarded(view)) {
                return chain.proceed();
            }
            Object result = chain.proceed();
            applyConfiguredViewTextSize((TextView) view, cfg);
            return result;
        }, float.class);

        session.hook(TextView.class, "setTextAppearance", chain -> {
            Object result = chain.proceed();
            Object view = chain.getThisObject();
            ModuleConfig cfg = session.config();
            if (cfg.getBoolean("lockscreen_custom_font_switch", false) && view instanceof TextView) {
                if (isLockScreenDateView(view)) {
                    applyConfiguredDateSize((TextView) view, cfg);
                } else if (isLockScreenClockView(view)) {
                    applyConfiguredTextSize((TextView) view, cfg);
                }
            }
            return result;
        }, Context.class, int.class);

        session.hook(TextView.class, "setTextAppearance", chain -> {
            Object result = chain.proceed();
            Object view = chain.getThisObject();
            ModuleConfig cfg = session.config();
            if (cfg.getBoolean("lockscreen_custom_font_switch", false) && view instanceof TextView) {
                if (isLockScreenDateView(view)) {
                    applyConfiguredDateSize((TextView) view, cfg);
                } else if (isLockScreenClockView(view)) {
                    applyConfiguredTextSize((TextView) view, cfg);
                }
            }
            return result;
        }, int.class);

        // 2. Hook TextView.onAttachedToWindow
        session.hook(TextView.class, "onAttachedToWindow", chain -> {
            Object result = chain.proceed();
            Object viewObj = chain.getThisObject();
            ModuleConfig cfg = session.config();
            if (cfg.getBoolean("lockscreen_custom_font_switch", false)
                    && isLockScreenClockOrDateView(viewObj) && viewObj instanceof TextView) {
                applyFontToTextView((TextView) viewObj, session, cfg);
            }
            return result;
        });

        // 3. Hook Mifavor TextClock
        Class<?> textClockCls = session.findOptionalClass("com.zte.mifavor.views.TextClock");
        if (textClockCls != null) {
            session.hookAny(textClockCls, new String[]{"onAttachedToWindow", "onTimeChanged", "refreshTime"}, chain -> {
                Object result = chain.proceed();
                ModuleConfig cfg = session.config();
                if (cfg.getBoolean("lockscreen_custom_font_switch", false)) {
                    Object thiz = chain.getThisObject();
                    if (thiz instanceof TextView && isLockScreenClockView(thiz)) {
                        applyFontToTextView((TextView) thiz, session, cfg);
                    }
                }
                return result;
            });
        }

        // 4. Hook normal lockscreen clock styles and containers.
        String[] clockStyleClasses = new String[]{
                "com.zte.mifavor.keyguard.settings.BaseLockScreenClock",
                "com.zte.mifavor.keyguard.settings.LockScreenClockDefault",
                "com.zte.mifavor.keyguard.settings.LockScreenClockHorizen",
                "com.zte.mifavor.keyguard.settings.LockScreenClockVertical",
                "com.zte.mifavor.keyguard.settings.LockScreenClockClip",
                "com.zte.mifavor.keyguard.settings.LockScreenClockArtword",
                "com.zte.mifavor.keyguard.settings.LockScreenClockIncarnation",
                "com.zte.mifavor.keyguard.settings.LockScreenClockStyleItem",
        };
        for (String clsName : clockStyleClasses) {
            Class<?> cls = session.findOptionalClass(clsName);
            if (cls != null) {
        session.hookAny(cls, new String[]{
                        "refreshClockViewFont", "refreshClockViewLayout", "onFinishInflate",
                        "onAttachedToWindow", "refreshTime", "updateClockFont"
                }, chain -> {
                    Object result = chain.proceed();
                    ModuleConfig cfg = session.config();
                    if (cfg.getBoolean("lockscreen_custom_font_switch", false)) {
                        Object target = chain.getThisObject();
                        if (target instanceof View) {
                            applyFontToClockHierarchy((View) target, session, cfg);
                        }
                    }
                    return result;
                });
            }
        }

        // 5. Hook ClockViewUtils.refreshTextViewLayout
        Class<?> clockUtils = session.findOptionalClass("com.zte.mifavor.keyguard.settings.ClockViewUtils");
        if (clockUtils != null) {
            session.hook(clockUtils, "refreshTextViewLayout", chain -> {
                Object result = chain.proceed();
                ModuleConfig cfg = session.config();
                if (cfg.getBoolean("lockscreen_custom_font_switch", false)) {
                    Object arg1 = chain.getArgs().get(1);
                    if (arg1 instanceof TextView && isLockScreenClockOrDateView(arg1)) {
                        applyFontToTextView((TextView) arg1, session, cfg);
                    }
                }
                return result;
            }, Context.class, TextView.class, int.class);

            session.hook(clockUtils, "refreshTextViewLayout", chain -> {
                Object result = chain.proceed();
                ModuleConfig cfg = session.config();
                if (cfg.getBoolean("lockscreen_custom_font_switch", false)) {
                    Object arg0 = chain.getArgs().get(0);
                    if (arg0 instanceof TextView && isLockScreenClockOrDateView(arg0)) {
                        applyFontToTextView((TextView) arg0, session, cfg);
                    }
                }
                return result;
            }, TextView.class, int.class);
        }

        // 6. KeyguardStatusView
        Class<?> statusView = session.findOptionalClass("com.zte.mifavor.keyguard.KeyguardStatusView");
        if (statusView != null) {
            session.hook(statusView, "onFinishInflate", chain -> {
                Object result = chain.proceed();
                ModuleConfig cfg = session.config();
                Object target = chain.getThisObject();
                if (cfg.getBoolean("lockscreen_custom_font_switch", false)) {
                    if (target instanceof View) {
                        applyFontToClockHierarchy((View) target, session, cfg);
                    }
                }
                return result;
            });
        }
    }

    private static final byte TAG_NONE = 1;
    private static final byte TAG_CLOCK = 2;
    private static final byte TAG_DATE = 3;
    private static final byte TAG_AOD = 4;

    private static final java.util.Map<View, Byte> sViewClassificationCache =
            new java.util.WeakHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<Integer, String> sResNameCache =
            new java.util.concurrent.ConcurrentHashMap<>();

    private static String getResourceEntryNameFast(View view) {
        int id = view.getId();
        if (id == View.NO_ID) {
            return "";
        }
        String cached = sResNameCache.get(id);
        if (cached != null) {
            return cached;
        }
        try {
            android.content.res.Resources res = view.getResources();
            if (res != null) {
                String name = res.getResourceEntryName(id);
                if (name != null) {
                    sResNameCache.put(id, name);
                    return name;
                }
            }
        } catch (Throwable ignored) {}
        sResNameCache.put(id, "");
        return "";
    }

    private static boolean containsIgnoreCase(String str, String search) {
        if (str == null || search == null) return false;
        final int len = search.length();
        final int max = str.length() - len;
        for (int i = 0; i <= max; i++) {
            if (str.regionMatches(true, i, search, 0, len)) {
                return true;
            }
        }
        return false;
    }

    private static byte classifyView(View view) {
        if (view == null) {
            return TAG_NONE;
        }
        Byte cached;
        synchronized (sViewClassificationCache) {
            cached = sViewClassificationCache.get(view);
        }
        if (cached != null) {
            return cached.byteValue();
        }

        byte result = computeViewClassification(view);
        synchronized (sViewClassificationCache) {
            sViewClassificationCache.put(view, Byte.valueOf(result));
        }
        return result;
    }

    private static byte computeViewClassification(View view) {
        if (isAodViewInternal(view)) {
            return TAG_AOD;
        }
        if (isLockScreenDateViewInternal(view)) {
            return TAG_DATE;
        }
        if (isLockScreenClockViewInternal(view)) {
            return TAG_CLOCK;
        }
        return TAG_NONE;
    }

    private static void applyFontToTextView(TextView tv, HookSession session, ModuleConfig cfg) {
        if (tv == null || !isLockScreenClockOrDateView(tv)) return;
        Context ctx = tv.getContext();
        Typeface customTf = getLockscreenTypeface(ctx, session, cfg);
        HookValues.runOnMain(tv, () -> {
            if (customTf != null) {
                tv.setTypeface(customTf);
            }
            applyConfiguredViewTextSize(tv, cfg);
        });
    }

    private static void applyConfiguredViewTextSize(TextView tv, ModuleConfig cfg) {
        if (isLockScreenDateView(tv)) {
            applyConfiguredDateSize(tv, cfg);
        } else {
            applyConfiguredTextSize(tv, cfg);
        }
    }

    private static boolean isLockScreenClockOrDateView(Object view) {
        if (!(view instanceof View)) {
            return false;
        }
        byte tag = classifyView((View) view);
        return tag == TAG_CLOCK || tag == TAG_DATE;
    }

    private static boolean isSizeGuarded(Object view) {
        return isLockScreenDateView(view)
                ? Boolean.TRUE.equals(DATE_SIZE_GUARD.get())
                : Boolean.TRUE.equals(FONT_SIZE_GUARD.get());
    }

    private static void applyConfiguredTextSize(TextView tv, ModuleConfig cfg) {
        int fontSizeSp = cfg.getIntFlexible("lockscreen_custom_font_size", 70);
        if (tv == null || fontSizeSp <= 0 || Boolean.TRUE.equals(FONT_SIZE_GUARD.get())) {
            return;
        }
        FONT_SIZE_GUARD.set(true);
        try {
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, fontSizeSp);
        } finally {
            FONT_SIZE_GUARD.set(false);
        }
    }

    private static void applyConfiguredDateSize(TextView tv, ModuleConfig cfg) {
        int dateSizeSp = cfg.getIntFlexible("lockscreen_custom_date_size", 24);
        if (tv == null || dateSizeSp <= 0 || Boolean.TRUE.equals(DATE_SIZE_GUARD.get())) {
            return;
        }
        DATE_SIZE_GUARD.set(true);
        try {
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, dateSizeSp);
        } finally {
            DATE_SIZE_GUARD.set(false);
        }
    }

    private static boolean isLockScreenDateView(Object obj) {
        if (!(obj instanceof View)) {
            return false;
        }
        return classifyView((View) obj) == TAG_DATE;
    }

    private static boolean isLockScreenDateViewInternal(View view) {
        if (view.getId() != View.NO_ID) {
            String name = getResourceEntryNameFast(view);
            if ("date_view".equals(name) || name.contains("keyguard_date")) {
                return true;
            }
        }
        ViewParent parent = view.getParent();
        int depth = 0;
        while (parent instanceof View && depth++ < 5) {
            View parentView = (View) parent;
            if (parentView.getId() != View.NO_ID) {
                String pname = getResourceEntryNameFast(parentView);
                if ("date_view_area".equals(pname)) {
                    return true;
                }
            }
            parent = parentView.getParent();
        }
        return false;
    }

    private static void applyFontToClockHierarchy(View root, HookSession session, ModuleConfig cfg) {
        if (root == null) return;
        if (root instanceof TextView && isLockScreenClockOrDateView(root)) {
            applyFontToTextView((TextView) root, session, cfg);
        }
        View clockView = root.findViewById(0x7f0b02c7);
        if (clockView instanceof TextView) {
            applyFontToTextView((TextView) clockView, session, cfg);
        }
        Object mClockView = HookValues.readField(root, "mClockView");
        if (mClockView instanceof TextView) {
            applyFontToTextView((TextView) mClockView, session, cfg);
        }
        if (root instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) root;
            for (int i = 0; i < vg.getChildCount(); i++) {
                View child = vg.getChildAt(i);
                if (child instanceof TextView && isLockScreenClockOrDateView(child)) {
                    applyFontToTextView((TextView) child, session, cfg);
                } else if (child instanceof ViewGroup) {
                    applyFontToClockHierarchy(child, session, cfg);
                }
            }
        }
    }

    private static boolean isLockScreenClockView(Object obj) {
        if (!(obj instanceof View)) return false;
        return classifyView((View) obj) == TAG_CLOCK;
    }

    private static boolean isLockScreenClockViewInternal(View view) {
        if (view.getId() == 0x7f0b02c7) return true;
        if (view.getId() != View.NO_ID) {
            String name = getResourceEntryNameFast(view);
            if ("clock_view".equals(name) || "keyguard_clock_view".equals(name)
                    || "lockscreen_clock".equals(name)) {
                return true;
            }
        }

        ViewParent parent = view.getParent();
        int depth = 0;
        while (parent instanceof View && depth++ < 6) {
            View pv = (View) parent;
            String pvClassName = pv.getClass().getName();
            if (containsIgnoreCase(pvClassName, "aod") || containsIgnoreCase(pvClassName, "doze")) {
                return false;
            }
            if (pvClassName.contains("LockScreenClock")
                    || pvClassName.contains("ClockStatusView")
                    || pvClassName.contains("KeyguardStatusView")) {
                if (view instanceof TextView) return true;
            }
            if (pv.getId() != View.NO_ID) {
                String pname = getResourceEntryNameFast(pv);
                if ("keyguard_clock_container".equals(pname)
                        || "keyguard_clock_style_default".equals(pname)
                        || "clock_area".equals(pname)
                        || pname.startsWith("keyguard_clock_style")) {
                    if (view instanceof TextView) return true;
                }
            }
            parent = pv.getParent();
        }
        return false;
    }

    private static boolean isAodView(Object obj) {
        if (!(obj instanceof View)) {
            return false;
        }
        return classifyView((View) obj) == TAG_AOD;
    }

    private static boolean isAodViewInternal(View view) {
        View current = view;
        for (int depth = 0; current != null && depth < 8; depth++) {
            String className = current.getClass().getName();
            if (containsIgnoreCase(className, "aod")
                    || containsIgnoreCase(className, "doze")
                    || containsIgnoreCase(className, "alwaysondisplay")
                    || containsIgnoreCase(className, "screenoff")) {
                return true;
            }
            if (current.getId() != View.NO_ID) {
                String resourceName = getResourceEntryNameFast(current);
                if (containsIgnoreCase(resourceName, "aod")
                        || containsIgnoreCase(resourceName, "doze")
                        || containsIgnoreCase(resourceName, "screen_off")
                        || containsIgnoreCase(resourceName, "screenoff")) {
                    return true;
                }
            }
            ViewParent parent = current.getParent();
            current = parent instanceof View ? (View) parent : null;
        }
        return false;
    }

    private static Typeface getLockscreenTypeface(android.content.Context context, HookSession session, ModuleConfig config) {
        String systemFontPath = config.getString("lockscreen_system_font_path", "");
        String importedFontName = config.getString("lockscreen_custom_font_imported_name", "");
        int weight = config.getIntFlexible("lockscreen_custom_font_weight", 400);
        long timestamp = config.getLong("lockscreen_custom_font_timestamp", 0L);

        Context ctx = context != null ? context : getAnyContext();
        String cacheKey = (systemFontPath == null ? "" : systemFontPath) + "|"
                + (importedFontName == null ? "" : importedFontName) + "|"
                + weight + "|" + timestamp;
        if (sCachedTypeface != null && cacheKey.equals(sCachedFontKey)) {
            return sCachedTypeface;
        }

        Typeface baseTypeface = null;
        // Priority 1: System-installed font (highest priority)
        if (systemFontPath != null && !systemFontPath.trim().isEmpty()) {
            File fontFile = new File(systemFontPath.trim());
            if (fontFile.exists() && fontFile.canRead()) {
                try {
                    baseTypeface = Typeface.createFromFile(fontFile);
                    session.logSmali("Landroid/graphics/Typeface;->createFromFile(Ljava/io/File;)Landroid/graphics/Typeface;",
                            "LOADED system font: " + systemFontPath);
                } catch (Throwable t) {
                    session.logSmali("Landroid/graphics/Typeface;->createFromFile(Ljava/io/File;)Landroid/graphics/Typeface;",
                            "FAILED to load system font: " + t.getMessage());
                }
            }
        }

        // Priority 2: Custom imported font
        if (baseTypeface == null && ctx != null && importedFontName != null && !importedFontName.trim().isEmpty()) {
            File cacheFile = new File(ctx.getCacheDir(), "lockscreen_" + Math.abs(importedFontName.hashCode()) + (timestamp > 0 ? ("_" + timestamp) : "") + ".ttf");
            if (!cacheFile.exists() || cacheFile.length() == 0) {
                try {
                    android.net.Uri fontUri = android.net.Uri.parse("content://dev.lackluster.redmagichelper.config_provider/font");
                    try (InputStream is = ctx.getContentResolver().openInputStream(fontUri);
                         FileOutputStream fos = new FileOutputStream(cacheFile)) {
                        if (is != null) {
                            byte[] buffer = new byte[8192];
                            int read;
                            while ((read = is.read(buffer)) != -1) {
                                fos.write(buffer, 0, read);
                            }
                            session.logSmali("Landroid/content/ContentResolver;->openInputStream(Landroid/net/Uri;)Ljava/io/InputStream;",
                                    "CACHED imported font file size=" + cacheFile.length());
                        }
                    }
                } catch (Throwable t) {
                    session.logSmali("Landroid/content/ContentResolver;->openInputStream", "Stream fallback: " + t.getMessage());
                    // Fallback to getCustomFontBytes bundle call
                    try {
                        android.net.Uri providerUri = android.net.Uri.parse("content://dev.lackluster.redmagichelper.config_provider");
                        Bundle bundle = ctx.getContentResolver().call(providerUri, "getCustomFontBytes", null, null);
                        if (bundle != null && bundle.getBoolean("success", false)) {
                            byte[] bytes = bundle.getByteArray("font_bytes");
                            if (bytes != null && bytes.length > 0) {
                                try (FileOutputStream fos = new FileOutputStream(cacheFile)) {
                                    fos.write(bytes);
                                }
                                session.logSmali("ConfigProvider->getCustomFontBytes", "CACHED imported font bytes=" + bytes.length);
                            }
                        }
                    } catch (Throwable t2) {
                        session.logSmali("ConfigProvider->getCustomFontBytes", "FAILED: " + t2.getMessage());
                    }
                }
            }
            if (cacheFile.exists() && cacheFile.length() > 0) {
                try {
                    baseTypeface = Typeface.createFromFile(cacheFile);
                    session.logSmali("Landroid/graphics/Typeface;->createFromFile", "LOADED imported font: " + importedFontName);
                } catch (Throwable t) {
                    session.logSmali("Landroid/graphics/Typeface;->createFromFile", "FAILED to load imported font: " + t.getMessage());
                }
            }
        }

        if (baseTypeface == null) {
            baseTypeface = Typeface.DEFAULT;
        }

        try {
            int clampedWeight = HookValues.clamp(weight, 100, 1000);
            sCachedTypeface = Typeface.create(baseTypeface, clampedWeight, false);
            sCachedFontKey = cacheKey;
            return sCachedTypeface;
        } catch (Throwable t) {
            sCachedTypeface = baseTypeface;
            sCachedFontKey = cacheKey;
            return baseTypeface;
        }
    }

    private static void installFlagSecureBypass(HookSession session) {
        // SystemUI owns several protected preview/screenshot windows. Remove
        // only FLAG_SECURE from Window.setFlags arguments in this process;
        // ordinary app windows remain untouched because this adapter is scoped
        // to com.android.systemui.
        session.hook(Window.class, "setFlags", chain -> {
            Object flags = HookValues.arg(chain, 0);
            Object mask = HookValues.arg(chain, 1);
            if (flags instanceof Integer && mask instanceof Integer
                    && ((((Integer) mask) & WindowManagerFlags.FLAG_SECURE) != 0)) {
                Object[] args = chain.getArgs().toArray();
                args[0] = ((Integer) flags) & ~WindowManagerFlags.FLAG_SECURE;
                args[1] = ((Integer) mask) & ~WindowManagerFlags.FLAG_SECURE;
                return chain.proceed(args);
            }
            return chain.proceed();
        }, int.class, int.class);
        session.log("SYSTEMUI_FLAG_SECURE_BYPASS_INSTALLED");
    }

    private static void installAlertWindowNotificationBypass(HookSession session) {
        String[] candidates = new String[]{
                "com.android.systemui.statusbar.notification.AlertWindowNotification",
                "com.android.systemui.statusbar.notification.row.AlertWindowNotification",
                "com.android.systemui.statusbar.notification.AlertingNotificationManager"
        };
        for (String name : candidates) {
            Class<?> type = session.findOptionalClass(name);
            if (type != null) {
                session.hookAny(type, new String[]{
                        "show", "post", "add", "onNotificationPosted"
                }, chain -> null);
                session.log("SYSTEMUI_ALERT_WINDOW_NOTIFICATION_BYPASS_INSTALLED class=" + name);
                return;
            }
        }
        // On Android 14-16 (RedMagicOS 11), AlertWindowNotification lives exclusively
        // in system_server (com.android.server.wm.AlertWindowNotification) and is handled
        // by SystemServerAdapter; do not record a false missing capability here.
        session.log("SYSTEMUI_ALERT_WINDOW_NOTIFICATION_DEFERRED_TO_SYSTEM_SERVER");
    }

    private static final class WindowManagerFlags {
        private static final int FLAG_SECURE = 0x00002000;

        private WindowManagerFlags() {
        }
    }

    private static void installTextClock(
            HookSession session,
            boolean secondsEnabled,
            boolean periodEnabled
    ) {
        if (secondsEnabled) {
            session.hook(TextClock.class, "setFormat12Hour", chain -> {
                Object value = HookValues.arg(chain, 0);
                if (value != null) {
                    return HookValues.proceedWithArgument(chain, 0, ClockPolicy.withSeconds(
                            String.valueOf(value), false));
                }
                return chain.proceed();
            }, CharSequence.class);
            session.hook(TextClock.class, "setFormat24Hour", chain -> {
                Object value = HookValues.arg(chain, 0);
                if (value != null) {
                    return HookValues.proceedWithArgument(chain, 0, ClockPolicy.withSeconds(
                            String.valueOf(value), true));
                }
                return chain.proceed();
            }, CharSequence.class);
        }

        session.hook(TextClock.class, "onTimeChanged", chain -> {
            Object result = chain.proceed();
            if (Boolean.TRUE.equals(TEXT_CLOCK_GUARD.get())
                    || !(chain.getThisObject() instanceof TextClock)) {
                return result;
            }
            TextClock clock = (TextClock) chain.getThisObject();
            TEXT_CLOCK_GUARD.set(true);
            try {
                if (secondsEnabled) {
                    CharSequence format24 = clock.getFormat24Hour();
                    CharSequence format12 = clock.getFormat12Hour();
                    clock.setFormat24Hour(ClockPolicy.withSeconds(
                            format24 == null ? null : format24.toString(), true));
                    clock.setFormat12Hour(ClockPolicy.withSeconds(
                            format12 == null ? null : format12.toString(), false));
                }
                if (periodEnabled) {
                    Locale locale = localeOf(clock);
                    if (ClockPolicy.isChinese(locale)) {
                        int hour = calendarOf(clock).get(Calendar.HOUR_OF_DAY);
                        String current = String.valueOf(clock.getText());
                        String adjusted = ClockPolicy.withPeriodPrefix(current, hour);
                        if (!TextUtils.equals(current, adjusted)) {
                            clock.setText(adjusted);
                        }
                    }
                }
            } catch (Throwable error) {
                session.log("SYSTEMUI_TEXT_CLOCK_UPDATE_FAILED "
                        + error.getClass().getSimpleName());
            } finally {
                TEXT_CLOCK_GUARD.set(false);
            }
            return result;
        });
    }

    private static void installStatusBarClock(
            HookSession session,
            boolean periodEnabled,
            boolean secondsEnabled
    ) {
        Class<?> clock = session.findClass("com.android.systemui.statusbar.policy.Clock");
        if (secondsEnabled) {
            session.hook(clock, "setShowSeconds", chain -> {
                return HookValues.proceedWithArgument(chain, 0, true);
            }, boolean.class);
            session.hook(clock, "onAttachedToWindow", chain -> {
                Object result = chain.proceed();
                HookValues.writeField(chain.getThisObject(), true, "mShowSeconds");
                return result;
            });
        }
        if (periodEnabled || secondsEnabled) {
            session.hook(clock, "updateClock", chain -> {
                Object owner = chain.getThisObject();
                if (secondsEnabled) {
                    HookValues.writeField(owner, true, "mShowSeconds");
                }
                Object result = chain.proceed();
                if (!(owner instanceof TextView)) {
                    return result;
                }
                TextView view = (TextView) owner;
                Calendar calendar = calendarOf(owner);
                String current = String.valueOf(view.getText());
                String adjusted = current;

                if (secondsEnabled && !adjusted.isEmpty()
                        && adjusted.indexOf(':') > 0 && adjusted.indexOf(':') == adjusted.lastIndexOf(':')) {
                    int sec = calendar.get(Calendar.SECOND);
                    adjusted = String.format(Locale.getDefault(), "%s:%02d", adjusted, sec);
                }
                if (periodEnabled && ClockPolicy.isChinese(localeOf(view))) {
                    adjusted = ClockPolicy.withPeriodPrefix(
                            adjusted, calendar.get(Calendar.HOUR_OF_DAY));
                }
                if (!TextUtils.equals(current, adjusted)) {
                    final String finalAdjusted = adjusted;
                    HookValues.runOnMain(view, () -> view.setText(finalAdjusted));
                }
                return result;
            });
        }
    }

    private static void installNotificationLimit(HookSession session) {
        ModuleConfig config = session.config();
        // remove_restrictions_window_number belongs to the WindowReply limit
        // in system_server; it must not change the unrelated status-bar
        // notification icon count.
        boolean enabled = config.getBoolean("statusbar_notif_max", false);
        if (!enabled) {
            return;
        }
        int configured = config.getIntFlexible("statusbar_notif_max_value", 10);
        int maximum = HookValues.clamp(configured, 1, 50);
        Class<?> container = session.findClass(
                "com.android.systemui.statusbar.phone.NotificationIconContainer");
        session.hook(container, "shouldForceOverflow", chain -> {
            if (chain.getArgs().size() > 3) {
                return HookValues.proceedWithArgument(chain, 3, maximum);
            }
            return chain.proceed();
        }, int.class, int.class, float.class, int.class);
        session.hook(container, "initResources", chain -> {
            Object result = chain.proceed();
            if (!HookValues.writeField(chain.getThisObject(), maximum, "mMaxStaticIcons")) {
                session.missing("field=com.android.systemui.statusbar.phone.NotificationIconContainer#mMaxStaticIcons");
            }
            return result;
        });
        session.log("SYSTEMUI_NOTIFICATION_LIMIT_INSTALLED max=" + maximum);
    }

    private static Locale localeOf(View view) {
        try {
            return view.getResources().getConfiguration().getLocales().get(0);
        } catch (Throwable ignored) {
            return Locale.getDefault();
        }
    }

    private static Calendar calendarOf(Object owner) {
        Object value = HookValues.readField(owner, "mCalendar");
        if (value instanceof Calendar) {
            return (Calendar) value;
        }
        return Calendar.getInstance();
    }
}
