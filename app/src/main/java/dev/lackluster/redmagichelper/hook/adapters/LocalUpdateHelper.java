package dev.lackluster.redmagichelper.hook.adapters;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.net.Uri;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.view.Menu;
import android.view.MenuItem;
import android.widget.Toast;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;

import dev.lackluster.redmagichelper.hook.HookSession;
import dev.lackluster.redmagichelper.util.HookLog;

/**
 * Adds a "本地更新" (Local Update) entry into {@code com.zte.zdm}'s top-right overflow menu
 * below "系统设置" and "体验版本", validates the picked A/B OTA zip (supporting ZIP64 >4GB),
 * and launches ZDM's native A/B {@code UpdateEngine} installer zero-copy via
 * {@code UpdateEngine.applyPayload(AssetFileDescriptor, String[])} (falling back to ZDM's
 * direct storage path {@code o1.i(ctx, path)} if needed).
 */
final class LocalUpdateHelper {
    static final int LOCAL_UPDATE_MENU_ID = 0x7f09f101;
    static final int LOCAL_UPDATE_REQUEST_CODE = 0x6c55;

    private static final String MENU_TITLE = "本地更新";
    private static final AtomicBoolean LAUNCH_IN_PROGRESS = new AtomicBoolean(false);

    private LocalUpdateHelper() {
    }

    static void injectMenuItem(Activity activity, Menu menu) {
        if (menu == null) {
            return;
        }
        MenuItem item = menu.findItem(LOCAL_UPDATE_MENU_ID);
        if (item == null) {
            item = menu.add(Menu.NONE, LOCAL_UPDATE_MENU_ID, 7, MENU_TITLE);
            item.setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER);
        }
        boolean visible = isOnMainProjectScreen(activity, menu);
        item.setVisible(visible);
        item.setEnabled(visible);
    }

    static void onLocalUpdateMenuClicked(Activity activity, HookSession session) {
        if (activity == null || activity.isFinishing()) {
            return;
        }
        if (LAUNCH_IN_PROGRESS.get()) {
            showToast(activity, "正在启动本地更新，请稍候");
            return;
        }
        if (isAbUpdateActiveOrPendingReboot(session)) {
            showToast(activity, "当前已有系统更新正在进行或等待重启");
            return;
        }
        try {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("*/*");
            activity.startActivityForResult(intent, LOCAL_UPDATE_REQUEST_CODE);
        } catch (Throwable error) {
            HookLog.error("com.zte.zdm", "LOCAL_UPDATE_PICKER_FAIL", error);
            showToast(activity, "无法打开文件选择器");
        }
    }

    static void onFilePickerResult(Activity activity, int resultCode, Intent data, HookSession session) {
        if (activity == null || activity.isFinishing()) {
            return;
        }
        if (resultCode != Activity.RESULT_OK || data == null || data.getData() == null) {
            return;
        }
        Uri uri = data.getData();
        String displayName = queryDisplayName(activity.getContentResolver(), uri);
        long reportedSize = queryFileSize(activity.getContentResolver(), uri);
        if (displayName != null && !displayName.toLowerCase(Locale.ROOT).endsWith(".zip")) {
            showErrorDialog(activity, "文件格式不支持", "请选择 .zip 格式的官方系统更新包。");
            return;
        }

        AlertDialog checkingDialog = new AlertDialog.Builder(activity)
                .setTitle(MENU_TITLE)
                .setMessage("正在解析更新包信息...")
                .setCancelable(false)
                .create();
        checkingDialog.show();

        new Thread(() -> {
            OtaPackageInfo info = inspectOtaZip(activity.getContentResolver(), uri, displayName, reportedSize);
            runOnUiThread(() -> {
                safeDismiss(checkingDialog);
                if (activity.isFinishing() || activity.isDestroyed()) {
                    return;
                }
                if (!info.inspected) {
                    showErrorDialog(
                            activity,
                            "无法读取更新包",
                            "所选文件不是有效的 ZIP 归档或当前文件提供方不支持随机读取，请将更新包放在本地存储（如 Download 目录）后重新选择。"
                    );
                    return;
                }
                if (!info.hasPayloadBin || !info.hasPayloadProperties) {
                    showErrorDialog(
                            activity,
                            "不是有效的 A/B 系统更新包",
                            "所选文件缺少 payload.bin 或 payload_properties.txt，无法用于本地升级。"
                    );
                    return;
                }
                if (!info.payloadStored || info.payloadDataOffset <= 0 || !info.payloadMagicOk) {
                    showErrorDialog(
                            activity,
                            "更新包格式不兼容",
                            "payload.bin 必须为未压缩存储格式（STORED）且包含有效 CrAU 头，请使用官方原始 OTA ZIP 包。"
                    );
                    return;
                }
                if (info.payloadHeaders == null || info.payloadHeaders.length == 0 || info.payloadSize <= 0) {
                    showErrorDialog(
                            activity,
                            "更新包元数据异常",
                            "无法从 payload_properties.txt 读取有效的升级参数。"
                    );
                    return;
                }
                showConfirmDialog(activity, uri, info, session);
            });
        }, "rmh-local-ota-inspect").start();
    }

    private static void showConfirmDialog(
            Activity activity,
            Uri uri,
            OtaPackageInfo info,
            HookSession session
    ) {
        StringBuilder msg = new StringBuilder();
        msg.append("文件：").append(info.displayName != null ? info.displayName : "update.zip");
        if (info.fileSize > 0) {
            msg.append("\n大小：").append(formatSize(info.fileSize));
        }
        if (info.targetVersion != null && !info.targetVersion.isEmpty()) {
            msg.append("\n目标版本：").append(info.targetVersion);
        }
        msg.append("\n类型：").append(info.isDelta ? "增量更新包（Delta OTA）" : "全量更新包（Full OTA）");
        if (info.isDelta) {
            msg.append("\n\n注意：检测到该包为增量更新包。若设备已 Root 或修改过 boot / init_boot / vendor_boot 等分区，升级会因源分区校验失败（错误码 720）而中止；建议先还原原厂分区或改用全量包。");
        } else {
            msg.append("\n\n将直接通过系统原生 A/B 升级引擎安装（无需额外复制文件），完成后需要重启设备生效。");
        }

        new AlertDialog.Builder(activity)
                .setTitle("确认本地更新")
                .setMessage(msg.toString())
                .setNegativeButton("取消", null)
                .setPositiveButton("开始更新", (d, which) -> startZeroCopyInstall(activity, uri, info, session))
                .show();
    }

    private static void startZeroCopyInstall(
            Activity activity,
            Uri uri,
            OtaPackageInfo info,
            HookSession session
    ) {
        if (!LAUNCH_IN_PROGRESS.compareAndSet(false, true)) {
            showToast(activity, "正在启动本地更新，请稍候");
            return;
        }

        Context appContext = activity.getApplicationContext();
        String directPath = resolveDirectStoragePath(uri, info.displayName, info.fileSize);

        new Thread(() -> {
            String errorMsg = null;
            boolean started = false;
            try {
                Object updateEngine = ensureAbEngineBound(appContext, session);
                prepareZdmLocalUpdateState(appContext, info, directPath, session);
                SystemUpdateAdapter.markUserLocalUpdateAllowed();

                // Primary path: ZDM's native "SD install direct" via direct file:// path.
                // On RedMagicOS 11, update_engine reads /storage/emulated/0/... directly with
                // zero copy, zero SELinux fd-use denials, and full native pause/resume support.
                if (directPath != null && new File(directPath).canRead()) {
                    Class<?> installHelper = session.findOptionalClass("com.zte.zdm.application.util.o1");
                    if (installHelper != null) {
                        runOnUiThread(() -> {
                            try {
                                HookValues.invokeStatic(installHelper, "i", appContext, directPath);
                            } catch (Throwable e) {
                                HookLog.error("com.zte.zdm", "LOCAL_UPDATE_O1_FAIL", e);
                            }
                        });
                        started = true;
                        session.log("LOCAL_UPDATE_STARTED via=o1.i_direct");
                    }
                }

                // Fallback path: Binder FD via UpdateEngine.applyPayload(AssetFileDescriptor, String[])
                if (!started && updateEngine != null) {
                    Throwable fdError = tryApplyPayloadViaFd(appContext, uri, info, updateEngine, session);
                    if (fdError == null) {
                        started = true;
                        session.log("LOCAL_UPDATE_STARTED via=applyPayloadFd");
                    } else {
                        HookLog.error("com.zte.zdm", "LOCAL_UPDATE_FD_FALLBACK", fdError);
                    }
                }

                if (!started) {
                    errorMsg = "无法将更新包传递给系统 A/B 升级引擎（UpdateEngine），请确认更新包位于本地存储（如 Download 目录）且未被占用。";
                }
            } catch (Throwable error) {
                HookLog.error("com.zte.zdm", "LOCAL_UPDATE_LAUNCH_FAIL", error);
                errorMsg = "启动本地更新失败：" + (error.getMessage() != null
                        ? error.getMessage()
                        : error.getClass().getSimpleName());
            } finally {
                LAUNCH_IN_PROGRESS.set(false);
            }

            if (!started) {
                final String finalErr = errorMsg;
                runOnUiThread(() -> {
                    if (!activity.isFinishing() && !activity.isDestroyed()) {
                        showErrorDialog(activity, "本地更新失败", finalErr != null ? finalErr : "未知错误");
                    } else {
                        showToast(appContext, finalErr != null ? finalErr : "本地更新失败");
                    }
                });
            }
        }, "rmh-local-ota-start").start();
    }

    private static Throwable tryApplyPayloadViaFd(
            Context appContext,
            Uri uri,
            OtaPackageInfo info,
            Object updateEngine,
            HookSession session
    ) {
        ParcelFileDescriptor pfd = null;
        AssetFileDescriptor afd = null;
        try {
            Method applyFdMethod = updateEngine.getClass().getMethod(
                    "applyPayload", AssetFileDescriptor.class, String[].class);

            pfd = appContext.getContentResolver().openFileDescriptor(uri, "r");
            if (pfd == null) {
                return new IllegalStateException("ContentResolver.openFileDescriptor returned null");
            }
            afd = new AssetFileDescriptor(pfd, info.payloadDataOffset, info.payloadSize);
            pfd = null; // owned by afd now

            // Prepare ZDM UI & running flags before invoking UpdateEngine, matching ABUpdateService + o1.i.
            Class<?> abService = session.findOptionalClass("com.zte.abupdate.ABUpdateService");
            if (abService != null) {
                Object cb = HookValues.invokeStatic(abService, "d");
                if (cb != null) {
                    HookValues.invoke(cb, "t", Boolean.TRUE);
                }
            }

            Class<?> cfgCls = session.findOptionalClass("com.zte.zdm.application.configuration.a");
            if (cfgCls != null) {
                Object cfg = HookValues.invokeStatic(cfgCls, "K", appContext);
                if (cfg != null) {
                    HookValues.invoke(cfg, "u", "running_activity", Integer.valueOf(4));
                }
            }

            Class<?> abUtil = session.findOptionalClass("com.zte.abupdate.util.d");
            if (abUtil != null) {
                HookValues.writeField(abUtil, Boolean.FALSE, "c");
                HookValues.writeField(abUtil, Boolean.TRUE, "e");
            }

            try {
                Class<?> wakeLockCls = session.findOptionalClass("com.zte.zdm.application.util.p0");
                if (wakeLockCls != null) {
                    HookValues.invokeStatic(wakeLockCls, "a");
                }
            } catch (Throwable ignored) {
            }
            try {
                Class<?> fotaBroadcaster = session.findOptionalClass("com.zte.zdm.application.util.y0");
                if (fotaBroadcaster != null) {
                    HookValues.invokeStatic(fotaBroadcaster, "c", appContext, "start_fota");
                }
            } catch (Throwable ignored) {
            }
            try {
                Settings.System.putInt(appContext.getContentResolver(), "fota_running", 1);
            } catch (Throwable ignored) {
            }

            // Switch MainActivity to UpdateComplete (mmi/x) native A/B progress view.
            Class<?> mainActCls = session.findOptionalClass("com.zte.zdm.application.mmi.MainActivity");
            if (mainActCls != null) {
                runOnUiThread(() -> {
                    try {
                        HookValues.invokeStatic(mainActCls, "I");
                    } catch (Throwable ignored) {
                    }
                });
            }

            applyFdMethod.invoke(updateEngine, afd, info.payloadHeaders);
            return null;
        } catch (Throwable error) {
            // Roll back running flags if applyPayloadFd failed so ZDM UI doesn't get stuck.
            try {
                Class<?> abUtil = session.findOptionalClass("com.zte.abupdate.util.d");
                if (abUtil != null) {
                    HookValues.writeField(abUtil, Boolean.FALSE, "e");
                }
                Class<?> cfgCls = session.findOptionalClass("com.zte.zdm.application.configuration.a");
                if (cfgCls != null) {
                    Object cfg = HookValues.invokeStatic(cfgCls, "K", appContext);
                    if (cfg != null) {
                        HookValues.invoke(cfg, "u", "running_activity", Integer.valueOf(0));
                    }
                }
            } catch (Throwable ignored) {
            }
            return error;
        } finally {
            if (afd != null) {
                try {
                    afd.close();
                } catch (Throwable ignored) {
                }
            }
            if (pfd != null) {
                try {
                    pfd.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static Object ensureAbEngineBound(Context appContext, HookSession session) {
        Class<?> abService = session.findOptionalClass("com.zte.abupdate.ABUpdateService");
        Class<?> abUtil = session.findOptionalClass("com.zte.abupdate.util.d");
        if (abService == null || abUtil == null) {
            return null;
        }
        try {
            Object cb = HookValues.invokeStatic(abService, "d");
            if (cb == null) {
                Class<?> cbCls = session.findOptionalClass("com.zte.abupdate.a");
                if (cbCls == null) {
                    return null;
                }
                Constructor<?> ctor = cbCls.getDeclaredConstructor(Context.class);
                ctor.setAccessible(true);
                cb = ctor.newInstance(appContext);
                HookValues.invokeStatic(abService, "n", cb);
                HookValues.invokeStatic(abUtil, "b", cb);
            } else {
                Object engine = HookValues.readField(abUtil, "a");
                if (engine == null) {
                    HookValues.invokeStatic(abUtil, "b", cb);
                }
            }
            return HookValues.readField(abUtil, "a");
        } catch (Throwable error) {
            HookLog.error("com.zte.zdm", "LOCAL_UPDATE_INIT_AB_ENGINE_FAIL", error);
            return null;
        }
    }

    private static void prepareZdmLocalUpdateState(
            Context appContext,
            OtaPackageInfo info,
            String directPath,
            HookSession session
    ) {
        String targetVersion = (info.targetVersion != null && !info.targetVersion.isEmpty())
                ? info.targetVersion
                : (info.displayName != null ? info.displayName : "本地更新包");
        String releaseNotes = "本地更新包：" + (info.displayName != null ? info.displayName : "update.zip");

        Class<?> cfgCls = session.findOptionalClass("com.zte.zdm.application.configuration.a");
        if (cfgCls != null) {
            Object cfg = HookValues.invokeStatic(cfgCls, "K", appContext);
            if (cfg != null) {
                if (directPath != null) {
                    HookValues.invoke(cfg, "x", "SDCardPath", directPath);
                }
                HookValues.invoke(cfg, "x", "sdcard_package_target_version", targetVersion);
                HookValues.invoke(cfg, "x", "update_releasenotes", releaseNotes);
                if (info.fileSize > 0) {
                    HookValues.invoke(cfg, "x", "update_history_size", formatSize(info.fileSize));
                }
            }
        }
        Class<?> o0Cls = session.findOptionalClass("com.zte.zdm.application.util.o0");
        if (o0Cls != null) {
            HookValues.invokeStatic(o0Cls, "K", targetVersion);
            HookValues.invokeStatic(o0Cls, "I", releaseNotes);
        }
        Class<?> mainActCls = session.findOptionalClass("com.zte.zdm.application.mmi.MainActivity");
        if (mainActCls != null) {
            // 1 = SDCard/local update type in MainActivity.E(int)
            HookValues.invokeStatic(mainActCls, "E", Integer.valueOf(1));
        }
    }

    private static String resolveDirectStoragePath(Uri uri, String displayName, long expectedSize) {
        if (uri == null) {
            return null;
        }
        try {
            if ("file".equalsIgnoreCase(uri.getScheme())) {
                return uri.getPath();
            }
            String authority = uri.getAuthority();
            if ("com.android.externalstorage.documents".equals(authority)) {
                String docId = DocumentsContract.getDocumentId(uri);
                if (docId != null) {
                    int colon = docId.indexOf(':');
                    if (colon > 0) {
                        String type = docId.substring(0, colon);
                        String rel = docId.substring(colon + 1);
                        if ("primary".equalsIgnoreCase(type)) {
                            return Environment.getExternalStorageDirectory().getAbsolutePath() + "/" + rel;
                        }
                    }
                }
            } else if ("com.android.providers.downloads.documents".equals(authority)) {
                String docId = DocumentsContract.getDocumentId(uri);
                if (docId != null && docId.startsWith("raw:")) {
                    return docId.substring(4);
                }
            }
            if (displayName != null && !displayName.isEmpty()) {
                File root = Environment.getExternalStorageDirectory();
                File[] candidates = new File[]{
                        new File(new File(root, "Download"), displayName),
                        new File(root, displayName)
                };
                for (File candidate : candidates) {
                    if (candidate.isFile() && candidate.canRead()
                            && (expectedSize <= 0 || candidate.length() == expectedSize)) {
                        return candidate.getAbsolutePath();
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static boolean isAbUpdateActiveOrPendingReboot(HookSession session) {
        try {
            Class<?> abUtil = session.findOptionalClass("com.zte.abupdate.util.d");
            if (abUtil != null && Boolean.TRUE.equals(HookValues.invokeStatic(abUtil, "f"))) {
                return true;
            }
            Class<?> abService = session.findOptionalClass("com.zte.abupdate.ABUpdateService");
            if (abService != null) {
                Object cb = HookValues.invokeStatic(abService, "d");
                if (cb != null && Boolean.TRUE.equals(HookValues.invokeNoArg(cb, "p"))) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static boolean isOnMainProjectScreen(Activity activity, Menu menu) {
        if (activity != null) {
            Object currentScreen = HookValues.readField(activity, "t");
            if (currentScreen != null) {
                return "com.zte.zdm.application.mmi.w".equals(currentScreen.getClass().getName());
            }
        }
        for (int i = 0; i < menu.size(); i++) {
            MenuItem existing = menu.getItem(i);
            if (existing != null && existing.getItemId() != LOCAL_UPDATE_MENU_ID && existing.isVisible()) {
                return true;
            }
        }
        return true;
    }

    private static OtaPackageInfo inspectOtaZip(
            ContentResolver resolver,
            Uri uri,
            String displayName,
            long reportedSize
    ) {
        OtaPackageInfo info = new OtaPackageInfo();
        info.displayName = displayName;
        info.fileSize = reportedSize;

        try (ParcelFileDescriptor pfd = resolver.openFileDescriptor(uri, "r")) {
            if (pfd == null) {
                return info;
            }
            try (FileInputStream fis = new FileInputStream(pfd.getFileDescriptor())) {
                FileChannel ch = fis.getChannel();
                long fileSize = ch.size();
                if (fileSize <= 22) {
                    return info;
                }
                if (info.fileSize <= 0) {
                    info.fileSize = fileSize;
                }

                // Locate End of Central Directory (EOCD) within the trailing 65557 bytes.
                int tailLen = (int) Math.min(fileSize, 65557L);
                long tailStart = fileSize - tailLen;
                ByteBuffer tail = readFully(ch, tailStart, tailLen);
                tail.order(ByteOrder.LITTLE_ENDIAN);

                int eocdPos = -1;
                for (int i = tailLen - 22; i >= 0; i--) {
                    if (tail.getInt(i) == 0x06054b50) {
                        eocdPos = i;
                        break;
                    }
                }
                if (eocdPos < 0) {
                    return info;
                }

                long cdSize = tail.getInt(eocdPos + 12) & 0xFFFFFFFFL;
                long cdOffset = tail.getInt(eocdPos + 16) & 0xFFFFFFFFL;
                long eocdAbsPos = tailStart + eocdPos;

                // Handle ZIP64 (>4GB full ROM zips).
                if (cdOffset == 0xFFFFFFFFL || cdSize == 0xFFFFFFFFL) {
                    long locatorPos = eocdAbsPos - 20;
                    if (locatorPos >= 0) {
                        ByteBuffer loc = readFully(ch, locatorPos, 20);
                        loc.order(ByteOrder.LITTLE_ENDIAN);
                        if (loc.getInt(0) == 0x07064b50) {
                            long z64EocdOffset = loc.getLong(8);
                            if (z64EocdOffset >= 0 && z64EocdOffset + 56 <= fileSize) {
                                ByteBuffer z64 = readFully(ch, z64EocdOffset, 56);
                                z64.order(ByteOrder.LITTLE_ENDIAN);
                                if (z64.getInt(0) == 0x06064b50) {
                                    cdSize = z64.getLong(40);
                                    cdOffset = z64.getLong(48);
                                }
                            }
                        }
                    }
                }

                if (cdOffset < 0 || cdSize <= 0 || cdSize > 16L * 1024L * 1024L || cdOffset + cdSize > fileSize) {
                    return info;
                }

                ByteBuffer cd = readFully(ch, cdOffset, (int) cdSize);
                cd.order(ByteOrder.LITTLE_ENDIAN);
                int pos = 0;
                int limit = (int) cdSize;

                long payloadLocalHeaderOffset = -1L;
                long payloadEntrySize = -1L;

                long propsLocalHeaderOffset = -1L;
                long propsCompSize = -1L;
                int propsMethod = -1;

                long metadataLocalHeaderOffset = -1L;
                long metadataCompSize = -1L;
                int metadataMethod = -1;

                while (pos + 46 <= limit) {
                    if (cd.getInt(pos) != 0x02014b50) {
                        break;
                    }
                    int method = cd.getShort(pos + 10) & 0xFFFF;
                    long compSize = cd.getInt(pos + 20) & 0xFFFFFFFFL;
                    long uncompSize = cd.getInt(pos + 24) & 0xFFFFFFFFL;
                    int nameLen = cd.getShort(pos + 28) & 0xFFFF;
                    int extraLen = cd.getShort(pos + 30) & 0xFFFF;
                    int commentLen = cd.getShort(pos + 32) & 0xFFFF;
                    long localHeaderOffset = cd.getInt(pos + 42) & 0xFFFFFFFFL;

                    int entryEnd = pos + 46 + nameLen + extraLen + commentLen;
                    if (entryEnd > limit) {
                        break;
                    }

                    byte[] nameBytes = new byte[nameLen];
                    cd.position(pos + 46);
                    cd.get(nameBytes);
                    String name = new String(nameBytes, StandardCharsets.UTF_8);

                    if ("payload.bin".equals(name)) {
                        long[] z64Vals = parseZip64Extra(cd, pos + 46 + nameLen, extraLen, uncompSize, compSize, localHeaderOffset);
                        info.hasPayloadBin = true;
                        info.payloadStored = (method == 0);
                        payloadEntrySize = z64Vals[0];
                        payloadLocalHeaderOffset = z64Vals[2];
                    } else if ("payload_properties.txt".equals(name)) {
                        long[] z64Vals = parseZip64Extra(cd, pos + 46 + nameLen, extraLen, uncompSize, compSize, localHeaderOffset);
                        info.hasPayloadProperties = true;
                        propsCompSize = z64Vals[1];
                        propsLocalHeaderOffset = z64Vals[2];
                        propsMethod = method;
                    } else if ("META-INF/com/android/metadata".equals(name)) {
                        long[] z64Vals = parseZip64Extra(cd, pos + 46 + nameLen, extraLen, uncompSize, compSize, localHeaderOffset);
                        metadataCompSize = z64Vals[1];
                        metadataLocalHeaderOffset = z64Vals[2];
                        metadataMethod = method;
                    }
                    pos = entryEnd;
                }

                info.inspected = true;

                // Resolve exact payload.bin data offset and verify CrAU magic header.
                if (info.hasPayloadBin && info.payloadStored && payloadLocalHeaderOffset >= 0) {
                    long dataOffset = computeLocalEntryDataOffset(ch, payloadLocalHeaderOffset);
                    if (dataOffset > 0 && dataOffset + 4 <= fileSize) {
                        info.payloadDataOffset = dataOffset;
                        ByteBuffer magic = readFully(ch, dataOffset, 4);
                        info.payloadMagicOk = magic.get(0) == 'C'
                                && magic.get(1) == 'r'
                                && magic.get(2) == 'A'
                                && magic.get(3) == 'U';
                    }
                    info.payloadSize = payloadEntrySize;
                }

                // Read payload_properties.txt headers & authoritative FILE_SIZE.
                if (propsLocalHeaderOffset >= 0 && propsCompSize > 0 && propsCompSize < 256 * 1024) {
                    String propsText = readZipEntryText(ch, propsLocalHeaderOffset, propsCompSize, propsMethod);
                    if (propsText != null) {
                        List<String> lines = new ArrayList<>();
                        for (String rawLine : propsText.split("\n")) {
                            String line = rawLine.trim();
                            if (line.isEmpty()) {
                                continue;
                            }
                            lines.add(line);
                            if (line.startsWith("FILE_SIZE=")) {
                                try {
                                    info.payloadSize = Long.parseLong(line.substring("FILE_SIZE=".length()).trim());
                                } catch (NumberFormatException ignored) {
                                }
                            }
                        }
                        info.payloadHeaders = lines.toArray(new String[0]);
                    }
                }

                // Read META-INF/com/android/metadata for version & Delta/Full detection.
                if (metadataLocalHeaderOffset >= 0 && metadataCompSize > 0 && metadataCompSize < 256 * 1024) {
                    String metadataText = readZipEntryText(ch, metadataLocalHeaderOffset, metadataCompSize, metadataMethod);
                    if (metadataText != null) {
                        parseOtaMetadata(metadataText, info);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return info;
    }

    private static long computeLocalEntryDataOffset(FileChannel ch, long localHeaderOffset) throws Exception {
        ByteBuffer lh = readFully(ch, localHeaderOffset, 30);
        lh.order(ByteOrder.LITTLE_ENDIAN);
        if (lh.getInt(0) != 0x04034b50) {
            return -1L;
        }
        int nameLen = lh.getShort(26) & 0xFFFF;
        int extraLen = lh.getShort(28) & 0xFFFF;
        return localHeaderOffset + 30L + nameLen + extraLen;
    }

    private static long[] parseZip64Extra(
            ByteBuffer buf,
            int extraStart,
            int extraLen,
            long uncompSize,
            long compSize,
            long localOffset
    ) {
        long[] res = new long[]{uncompSize, compSize, localOffset};
        int p = extraStart;
        int end = extraStart + extraLen;
        while (p + 4 <= end) {
            int headerId = buf.getShort(p) & 0xFFFF;
            int dataSize = buf.getShort(p + 2) & 0xFFFF;
            p += 4;
            if (p + dataSize > end) {
                break;
            }
            if (headerId == 0x0001) {
                int cursor = p;
                if (res[0] == 0xFFFFFFFFL && cursor + 8 <= p + dataSize) {
                    res[0] = buf.getLong(cursor);
                    cursor += 8;
                }
                if (res[1] == 0xFFFFFFFFL && cursor + 8 <= p + dataSize) {
                    res[1] = buf.getLong(cursor);
                    cursor += 8;
                }
                if (res[2] == 0xFFFFFFFFL && cursor + 8 <= p + dataSize) {
                    res[2] = buf.getLong(cursor);
                }
                break;
            }
            p += dataSize;
        }
        return res;
    }

    private static String readZipEntryText(
            FileChannel ch,
            long localHeaderOffset,
            long compSize,
            int method
    ) throws Exception {
        long dataOffset = computeLocalEntryDataOffset(ch, localHeaderOffset);
        if (dataOffset < 0) {
            return null;
        }
        ByteBuffer dataBuf = readFully(ch, dataOffset, (int) compSize);
        byte[] raw = dataBuf.array();
        if (method == 0) {
            return new String(raw, StandardCharsets.UTF_8);
        }
        if (method == 8) {
            Inflater inflater = new Inflater(true);
            try (InflaterInputStream iis = new InflaterInputStream(new ByteArrayInputStream(raw), inflater);
                 ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
                byte[] tmp = new byte[4096];
                int n;
                while ((n = iis.read(tmp)) != -1) {
                    baos.write(tmp, 0, n);
                }
                return baos.toString("UTF-8");
            } finally {
                inflater.end();
            }
        }
        return null;
    }

    private static void parseOtaMetadata(String text, OtaPackageInfo info) {
        Map<String, String> map = new HashMap<>();
        for (String line : text.split("\n")) {
            int eq = line.indexOf('=');
            if (eq > 0) {
                String k = line.substring(0, eq).trim();
                String v = line.substring(eq + 1).trim();
                map.put(k, v);
            }
        }
        String preBuild = map.get("pre-build");
        String preInc = map.get("pre-build-incremental");
        info.isDelta = (preBuild != null && !preBuild.isEmpty()) || (preInc != null && !preInc.isEmpty());

        String postBuild = map.get("post-build");
        String postInc = map.get("post-build-incremental");
        if (postInc != null && !postInc.isEmpty()) {
            info.targetVersion = postInc;
        } else if (postBuild != null && !postBuild.isEmpty()) {
            info.targetVersion = postBuild;
        }
    }

    private static ByteBuffer readFully(FileChannel ch, long offset, int length) throws Exception {
        ByteBuffer buf = ByteBuffer.allocate(length);
        long pos = offset;
        while (buf.hasRemaining()) {
            int n = ch.read(buf, pos);
            if (n < 0) {
                throw new IllegalStateException("Unexpected EOF while reading zip");
            }
            pos += n;
        }
        buf.flip();
        return buf;
    }

    private static String queryDisplayName(ContentResolver resolver, Uri uri) {
        try (Cursor c = resolver.query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) {
                    return c.getString(idx);
                }
            }
        } catch (Throwable ignored) {
        }
        return uri.getLastPathSegment();
    }

    private static long queryFileSize(ContentResolver resolver, Uri uri) {
        try (Cursor c = resolver.query(uri, new String[]{OpenableColumns.SIZE}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.SIZE);
                if (idx >= 0 && !c.isNull(idx)) {
                    return c.getLong(idx);
                }
            }
        } catch (Throwable ignored) {
        }
        return -1L;
    }

    private static String formatSize(long bytes) {
        if (bytes < 1024L) {
            return bytes + " B";
        }
        double kb = bytes / 1024.0;
        if (kb < 1024.0) {
            return String.format(Locale.ROOT, "%.1f KB", kb);
        }
        double mb = kb / 1024.0;
        if (mb < 1024.0) {
            return String.format(Locale.ROOT, "%.1f MB", mb);
        }
        return String.format(Locale.ROOT, "%.2f GB", mb / 1024.0);
    }

    private static void showErrorDialog(Activity activity, String title, String message) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            return;
        }
        new AlertDialog.Builder(activity)
                .setTitle(title)
                .setMessage(message)
                .setPositiveButton("知道了", null)
                .show();
    }

    private static void showToast(Context ctx, String msg) {
        if (ctx == null) {
            return;
        }
        runOnUiThread(() -> {
            try {
                Toast.makeText(ctx.getApplicationContext(), msg, Toast.LENGTH_SHORT).show();
            } catch (Throwable ignored) {
            }
        });
    }

    private static void safeDismiss(AlertDialog dialog) {
        if (dialog == null) {
            return;
        }
        try {
            if (dialog.isShowing()) {
                dialog.dismiss();
            }
        } catch (Throwable ignored) {
        }
    }

    private static void runOnUiThread(Runnable action) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action.run();
        } else {
            new Handler(Looper.getMainLooper()).post(action);
        }
    }

    private static final class OtaPackageInfo {
        String displayName;
        long fileSize = -1L;
        boolean inspected;
        boolean hasPayloadBin;
        boolean payloadStored;
        boolean payloadMagicOk;
        long payloadDataOffset = -1L;
        long payloadSize = -1L;
        boolean hasPayloadProperties;
        String[] payloadHeaders;
        boolean isDelta;
        String targetVersion;
    }
}
