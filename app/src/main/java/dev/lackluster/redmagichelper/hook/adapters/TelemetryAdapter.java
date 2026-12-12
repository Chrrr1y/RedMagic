package dev.lackluster.redmagichelper.hook.adapters;

import android.app.Service;
import android.app.job.JobParameters;
import android.app.job.JobService;

import java.lang.reflect.Method;

import dev.lackluster.redmagichelper.hook.HostAdapter;
import dev.lackluster.redmagichelper.hook.HookSession;

/**
 * Blocks OEM telemetry, location/app-list/usage reporting, and ad/cloud-update
 * uploads across {@code com.zte.analytics}, {@code com.zte.zteconfigupdate},
 * {@code cn.zte.aftersale}, {@code com.zte.aliveupdate}, and
 * {@code com.zte.mifavor.suggest}.
 */
public final class TelemetryAdapter implements HostAdapter {
    @Override
    public void install(HookSession session) {
        if (!session.config().getBoolean("disable_telemetry", false)) {
            session.log("TELEMETRY_BLOCK_DISABLED");
            return;
        }

        String pkg = session.packageName();
        switch (pkg) {
            case "com.zte.analytics":
                installAnalyticsHooks(session);
                break;
            case "com.zte.zteconfigupdate":
                installCloudUpdateHooks(session);
                break;
            case "cn.zte.aftersale":
                installAfterSaleHooks(session);
                break;
            case "com.zte.aliveupdate":
                installAliveUpdateHooks(session);
                break;
            case "com.zte.mifavor.suggest":
                installSuggestHooks(session);
                break;
            default:
                break;
        }
        session.log("TELEMETRY_CAPABILITY_SCAN_COMPLETE pkg=" + pkg);
    }

    private static void installAnalyticsHooks(HookSession session) {
        // Core event collector service
        Class<?> dataCollection = session.findOptionalClass(
                "com.zte.analytics.datacollection.DataCollectionService");
        if (dataCollection != null) {
            hookAllMethodsReturn(session, dataCollection, "onStartCommand", Service.START_NOT_STICKY);
            hookAllMethodsReturn(session, dataCollection, "c", null);
            hookAllMethodsReturn(session, dataCollection, "d", null);
        }

        // Periodic installed-app list, firewall/power/app-lock & GameSpace list uploader
        Class<?> periodicWork = session.findOptionalClass(
                "com.zte.analytics.datacollection.PeriodicWork");
        if (periodicWork != null) {
            hookAllMethodsReturn(session, periodicWork, "onStartCommand", Service.START_NOT_STICKY);
            hookAllMethodsReturn(session, periodicWork, "j", null);
            hookAllMethodsReturn(session, periodicWork, "o", null);
            hookAllMethodsReturn(session, periodicWork, "p", null);
        }

        // Scheduled upload JobService
        hookJobServiceAbort(session, "com.zte.analytics.datacollection.UploadLogJob");

        // Cloud analytics check & version summary (location + RootFlag) & log uploader services
        Class<?> cloudCheck = session.findOptionalClass(
                "com.zte.analytics.datacollection.CloudAnalyticsCheckService");
        if (cloudCheck != null) {
            hookAllMethodsReturn(session, cloudCheck, "onHandleIntent", null);
            hookAllMethodsReturn(session, cloudCheck, "b", Boolean.FALSE);
        }

        Class<?> versionSummary = session.findOptionalClass(
                "com.zte.analytics.datacollection.TrackVersionSummaryService");
        if (versionSummary != null) {
            hookAllMethodsReturn(session, versionSummary, "onStartCommand", Service.START_NOT_STICKY);
            hookAllMethodsReturn(session, versionSummary, "h", null);
            hookAllMethodsReturn(session, versionSummary, "l", null);
        }

        Class<?> logUpload = session.findOptionalClass(
                "com.zte.analytics.loganalyticsupload.LogUploadService");
        if (logUpload != null) {
            hookAllMethodsReturn(session, logUpload, "onStartCommand", Service.START_NOT_STICKY);
            hookAllMethodsReturn(session, logUpload, "handleUploadMsg", null);
            hookAllMethodsReturn(session, logUpload, "reportLogTable", Boolean.FALSE);
        }

        Class<?> feedbackUploader = session.findOptionalClass(
                "com.zte.analytics.loganalyticsupload.FeedBackLogUploader");
        if (feedbackUploader != null) {
            hookAllMethodsReturn(session, feedbackUploader, "doUploaderLog", null);
            hookAllMethodsReturn(session, feedbackUploader, "initAliOSS", null);
        }

        Class<?> notificationSvc = session.findOptionalClass(
                "com.zte.analytics.datacollection.NotificationService");
        if (notificationSvc != null) {
            hookAllMethodsReturn(session, notificationSvc, "onNotificationPosted", null);
            hookAllMethodsReturn(session, notificationSvc, "onNotificationRemoved", null);
        }

        Class<?> gameStatusSvc = session.findOptionalClass(
                "com.zte.analytics.datacollection.GameStatusService");
        if (gameStatusSvc != null) {
            hookAllMethodsReturn(session, gameStatusSvc, "onStartCommand", Service.START_NOT_STICKY);
        }

        // Block all wakeup / trigger receivers
        String[] receivers = {
                "com.zte.analytics.datacollection.BootReceiver",
                "com.zte.analytics.datacollection.DataAlarmReceiver",
                "com.zte.analytics.datacollection.CloudAnalyticsReceiver",
                "com.zte.analytics.datacollection.RecognitionReceiver",
                "com.zte.analytics.datacollection.PayReceiver",
                "com.zte.analytics.datacollection.AntutuTestReceiver",
                "com.zte.analytics.loganalyticsupload.loganalyticsuploadReceiver",
                "com.zte.analytics.push.PushReceiver",
                "com.zte.analytics.push.nubia.MyPushMessageReceiver"
        };
        hookReceiversAbort(session, receivers);
        session.log("ANALYTICS_ZTE_BLOCKED");
    }

    private static void installCloudUpdateHooks(HookSession session) {
        hookReceiversAbort(session, new String[]{
                "com.zte.zteconfigupdate.CloudUpdateBootCompletedReceiver",
                "com.zte.zteconfigupdate.CloudUpdatePackageChangeReceiver"
        });

        Class<?> serviceTask = session.findOptionalClass(
                "com.zte.zteconfigupdate.CloudUpdateServiceTask");
        if (serviceTask != null) {
            String[] taskMethods = {
                    "startGetPhoneInfo",
                    "startUpdateDayGet",
                    "startUpdateFromJob",
                    "startUpdateManualData",
                    "startUpdatePushData",
                    "startUpdateStatus"
            };
            for (String mName : taskMethods) {
                hookAllMethodsReturn(session, serviceTask, mName, null);
            }
        }

        Class<?> requestService = session.findOptionalClass(
                "com.zte.zteconfigupdate.service.CloudRequestService");
        if (requestService != null) {
            String[] reqMethods = {
                    "doRequestConfig",
                    "doRequesPhoneInfo",
                    "doRequesStatus",
                    "reportCloudResult",
                    "reportUpdateResult",
                    "reportTestResult",
                    "retryRequestDelayed",
                    "getOssFileProcess"
            };
            for (String mName : reqMethods) {
                hookAllMethodsReturn(session, requestService, mName, null);
            }
        }

        Class<?> retryJob = session.findOptionalClass(
                "com.zte.zteconfigupdate.service.CloudUpdateRetryJobService");
        if (retryJob != null) {
            hookAllMethodsReturn(session, retryJob, "schedulePeriodicStrategy", null);
            hookAllMethodsReturn(session, retryJob, "scheduleUpdateStrategyForInit", null);
            hookAllMethodsReturn(session, retryJob, "scheduleUpdateStrategyForPush", null);
            hookJobServiceAbort(session, retryJob);
        }

        Class<?> feedbackUploader = session.findOptionalClass(
                "com.zte.zteconfigupdate.service.FeedBackLogUploader");
        if (feedbackUploader != null) {
            hookAllMethodsReturn(session, feedbackUploader, "getOssFile", null);
        }
        session.log("ZTE_CLOUD_UPDATE_BLOCKED");
    }

    private static void installAfterSaleHooks(HookSession session) {
        // Block GPS / network location harvesting
        Class<?> myLocation = session.findOptionalClass("cn.zte.aftersale.MyLocation");
        if (myLocation != null) {
            hookAllMethodsReturn(session, myLocation, "init", null);
            hookAllMethodsReturn(session, myLocation, "getLocation", null);
        }

        // Block HTTP uploads to sor.zte.com.cn / report.redmagic.com / ctm.zte.com.cn
        Class<?> httpClient = session.findOptionalClass("cn.zte.aftersale.AfterSaleHttpClient");
        if (httpClient != null) {
            for (Method m : session.findMethods(httpClient, "sendData")) {
                if (m.getReturnType() == boolean.class) {
                    session.hook(m, chain -> Boolean.FALSE);
                } else {
                    session.hook(m, chain -> null);
                }
            }
            hookAllMethodsReturn(session, httpClient, "sendDatatToCloud", null);
            hookAllMethodsReturn(session, httpClient, "initHttpURLConnection", null);
        }

        Class<?> service = session.findOptionalClass("cn.zte.aftersale.AfterSaleService");
        if (service != null) {
            hookAllMethodsReturn(session, service, "onStartCommand", Service.START_NOT_STICKY);
            hookAllMethodsReturn(session, service, "isOKtoSend", Boolean.FALSE);
            hookAllMethodsReturn(session, service, "isOkToCloud", Boolean.FALSE);
        }

        hookReceiversAbort(session, new String[]{
                "cn.zte.aftersale.BootCompletedReceiver",
                "cn.zte.aftersale.CloudReportRecevier",
                "cn.zte.aftersale.NetworkStatusReceiver",
                "cn.zte.aftersale.PhoneHangupReceiver"
        });
        session.log("ZTE_AFTERSALE_BLOCKED");
    }

    private static void installAliveUpdateHooks(HookSession session) {
        // Block tlib app-list & usage-stats collector and push reporting
        Class<?> ntfyService = session.findOptionalClass("com.system.tlib.HandleNtfyResultService");
        if (ntfyService != null) {
            hookAllMethodsReturn(session, ntfyService, "onHandleIntent", null);
        }
        Class<?> detectService = session.findOptionalClass(
                "com.system.tlib.detect.DetectiveHandlerService");
        if (detectService != null) {
            hookAllMethodsReturn(session, detectService, "onHandleIntent", null);
        }
        hookJobServiceAbort(session, "com.system.tlib.detect.DetectiveHandlerJobService");

        String[] services = {
                "com.zte.aliveupdate.autoupdate.AutoUpdateService",
                "com.zte.aliveupdate.service.AliveCoreService",
                "com.zte.aliveupdate.service.AliveDownloadZteAppService",
                "com.zte.aliveupdate.service.AlivePushMessageService",
                "com.zte.aliveupdate.service.AssistService",
                "com.zte.aliveupdate.service.PushIntentService",
                "com.zte.aliveupdate.service.UpdateAppsService",
                "com.zte.aliveupdate.service.UpdateClientService",
                "com.zte.aliveupdate.service.WakeupService"
        };
        for (String clsName : services) {
            Class<?> svc = session.findOptionalClass(clsName);
            if (svc != null) {
                hookAllMethodsReturn(session, svc, "onStartCommand", Service.START_NOT_STICKY);
                hookAllMethodsReturn(session, svc, "onHandleIntent", null);
            }
        }

        hookReceiversAbort(session, new String[]{
                "com.system.tlib.PackageInstallReceiver",
                "com.system.tlib.PushCallbackReceiver",
                "com.system.tlib.RuntimeReceiver",
                "com.zte.aliveupdate.receiver.AlarmReceiver",
                "com.zte.aliveupdate.receiver.AliveDownloadedReceiver",
                "com.zte.aliveupdate.receiver.AliveInstallReceiver",
                "com.zte.aliveupdate.receiver.ApexRebootReceiver",
                "com.zte.aliveupdate.receiver.ClickPushMessageReceiver",
                "com.zte.aliveupdate.receiver.CloudBackupSwitchBroadcastReceiver",
                "com.zte.aliveupdate.receiver.NotificationBeforeDownloadReceiver",
                "com.zte.aliveupdate.receiver.PhoneBootWizardReceiver",
                "com.zte.aliveupdate.receiver.ScreenBroadcastReceiver",
                "com.zte.aliveupdate.receiver.StartServiceReceiver",
                "com.zte.aliveupdate.receiver.SystemBroadcastReceiver",
                "com.zte.aliveupdate.receiver.UpsPushReceiver"
        });
        session.log("ZTE_ALIVEUPDATE_BLOCKED");
    }

    private static void installSuggestHooks(HookSession session) {
        // Block embedded com.huanju.ssp ad SDK (Wi-Fi BSSID/SSID/MAC + Location + CellInfo)
        Class<?> adManager = session.findOptionalClass("com.huanju.ssp.sdk.inf.AdManagerImpl");
        if (adManager != null) {
            hookAllMethodsReturn(session, adManager, "init", Boolean.FALSE);
            hookAllMethodsReturn(session, adManager, "isAdInit", Boolean.FALSE);
            String[] adMethods = {
                    "reportErrorCach",
                    "recommendPackage",
                    "reqNativeAd",
                    "reqNotifyNativeAd",
                    "reqRewardVideoAd",
                    "reqSearchAd",
                    "showBanner",
                    "showSplashAd",
                    "showFuseSplashAd",
                    "showInsertAdView"
            };
            for (String mName : adMethods) {
                hookAllMethodsReturn(session, adManager, mName, null);
            }
        }

        String[] reportTasks = {
                "com.huanju.ssp.base.core.report.track.ReportTrackerTask",
                "com.huanju.ssp.base.core.report.track.ReportAdUrlTask"
        };
        for (String clsName : reportTasks) {
            Class<?> task = session.findOptionalClass(clsName);
            if (task != null) {
                hookAllMethodsReturn(session, task, "run", null);
            }
        }

        String[] reportProcessors = {
                "com.huanju.ssp.base.core.report.track.ReportTrackerProcessor",
                "com.huanju.ssp.base.core.report.track.ReportAdUrlProcessor"
        };
        for (String clsName : reportProcessors) {
            Class<?> proc = session.findOptionalClass(clsName);
            if (proc != null) {
                hookAllMethodsReturn(session, proc, "createNetTask", null);
            }
        }

        Class<?> netConfig = session.findOptionalClass(
                "com.zte.mifavor.suggest.config.data.SuggestNetConfigResult");
        if (netConfig != null) {
            hookAllMethodsReturn(session, netConfig, "isAvailable", Boolean.FALSE);
        }
        Class<?> netResult = session.findOptionalClass(
                "com.zte.mifavor.suggest.config.data.SuggestNetResult");
        if (netResult != null) {
            hookAllMethodsReturn(session, netResult, "isAvailable", Boolean.FALSE);
        }
        session.log("ZTE_SUGGEST_BLOCKED");
    }

    private static void hookReceiversAbort(HookSession session, String[] classNames) {
        for (String clsName : classNames) {
            Class<?> receiver = session.findOptionalClass(clsName);
            if (receiver != null) {
                hookAllMethodsReturn(session, receiver, "onReceive", null);
            }
        }
    }

    private static void hookJobServiceAbort(HookSession session, String className) {
        Class<?> jobCls = session.findOptionalClass(className);
        if (jobCls != null) {
            hookJobServiceAbort(session, jobCls);
        }
    }

    private static void hookJobServiceAbort(HookSession session, Class<?> jobCls) {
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

    private static void hookAllMethodsReturn(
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
