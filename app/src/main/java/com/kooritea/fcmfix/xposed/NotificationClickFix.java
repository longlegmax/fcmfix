package com.kooritea.fcmfix.xposed;

import android.app.Notification;
import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Intent;
import android.os.Binder;
import android.os.Build;
import android.os.IBinder;
import android.os.IInterface;
import android.service.notification.StatusBarNotification;

import com.kooritea.fcmfix.libxposed.XC_MethodHook;
import com.kooritea.fcmfix.libxposed.XposedBridge;
import com.kooritea.fcmfix.libxposed.XposedHelpers;
import com.kooritea.fcmfix.util.FcmFixConfig;
import com.kooritea.fcmfix.util.NotificationIntentTracker;
import com.kooritea.fcmfix.util.SystemFreezeController;
import com.kooritea.fcmfix.util.XposedUtils;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/**
 * Unfreezes system-frozen allowlisted apps synchronously when the user taps a notification
 * (body or action button), keeping them unfrozen without scheduling delayed refreeze.
 */
public class NotificationClickFix extends XposedModule {

    private static final int USER_UID_RANGE = 100000;
    private static final NotificationIntentTracker TRACKER = new NotificationIntentTracker();
    private static volatile int cachedSystemUiAppId = -1;

    public NotificationClickFix(ClassLoader classLoader) {
        super(classLoader);
        try {
            this.startHookNotificationEnqueue();
        } catch (Throwable e) {
            printLog("hook error NotificationClickFix(enqueue): " + e.getMessage());
        }
        try {
            this.startHookPendingIntentSend();
        } catch (Throwable e) {
            printLog("hook error NotificationClickFix(sendInner): " + e.getMessage());
        }
    }

    private void startHookNotificationEnqueue() {
        Class<?> nmsClass = XposedHelpers.findClassIfExists(
                "com.android.server.notification.NotificationManagerService",
                classLoader
        );
        if (nmsClass != null) {
            Method enqueueMethod = XposedUtils.tryFindMethodMostParam(nmsClass, "enqueueNotificationInternal");
            if (enqueueMethod != null) {
                Class<?>[] paramTypes = enqueueMethod.getParameterTypes();
                int notificationIndex = findParamIndex(paramTypes, Notification.class);
                int pkgIndex = findParamIndex(paramTypes, String.class);
                if (notificationIndex >= 0) {
                    final int finalNotificationIndex = notificationIndex;
                    final int finalPkgIndex = pkgIndex;
                    XposedBridge.hookMethod(enqueueMethod, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (param.args == null || finalNotificationIndex >= param.args.length) {
                                return;
                            }
                            Object arg = param.args[finalNotificationIndex];
                            if (!(arg instanceof Notification)) {
                                return;
                            }
                            String ownerPkg = (finalPkgIndex >= 0
                                    && finalPkgIndex < param.args.length
                                    && param.args[finalPkgIndex] instanceof String)
                                    ? (String) param.args[finalPkgIndex]
                                    : null;
                            recordNotificationIntents((Notification) arg, ownerPkg);
                        }
                    });
                    return;
                }
            }
        }

        Class<?> recordClass = XposedHelpers.findClassIfExists(
                "com.android.server.notification.NotificationRecord",
                classLoader
        );
        if (recordClass == null) {
            printLog("NotificationClickFix: notification enqueue hook target not found");
            return;
        }
        Constructor<?> bestCtor = null;
        int bestSbnIndex = -1;
        for (Constructor<?> ctor : recordClass.getDeclaredConstructors()) {
            Class<?>[] paramTypes = ctor.getParameterTypes();
            int sbnIndex = findParamIndex(paramTypes, StatusBarNotification.class);
            if (sbnIndex >= 0 && (bestCtor == null || paramTypes.length > bestCtor.getParameterTypes().length)) {
                bestCtor = ctor;
                bestSbnIndex = sbnIndex;
            }
        }
        if (bestCtor == null) {
            printLog("NotificationClickFix: NotificationRecord constructor not found");
            return;
        }
        final int finalSbnIndex = bestSbnIndex;
        bestCtor.setAccessible(true);
        XposedBridge.hookMethod(bestCtor, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (param.args == null || finalSbnIndex >= param.args.length) {
                    return;
                }
                Object arg = param.args[finalSbnIndex];
                if (arg instanceof StatusBarNotification) {
                    StatusBarNotification sbn = (StatusBarNotification) arg;
                    recordNotificationIntents(sbn.getNotification(), sbn.getPackageName());
                }
            }
        });
    }

    private void startHookPendingIntentSend() {
        Class<?> pirClass = XposedHelpers.findClassIfExists(
                "com.android.server.am.PendingIntentRecord",
                classLoader
        );
        if (pirClass == null) {
            printLog("NotificationClickFix: PendingIntentRecord not found");
            return;
        }
        Method sendInnerMethod = XposedUtils.tryFindMethodMostParam(pirClass, "sendInner");
        if (sendInnerMethod == null) {
            printLog("NotificationClickFix: PendingIntentRecord.sendInner not found");
            return;
        }
        final int intentArgIndex = findParamIndex(sendInnerMethod.getParameterTypes(), Intent.class);
        XposedBridge.hookMethod(sendInnerMethod, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (!isBootComplete) {
                    return;
                }
                Object record = param.thisObject;
                if (record == null || isRecordCanceled(record)) {
                    return;
                }
                if (!getBooleanConfig(
                        FcmFixConfig.KEY_ENABLE_SYSTEM_FROZEN_APP,
                        FcmFixConfig.DEFAULT_ENABLE_SYSTEM_FROZEN_APP
                )) {
                    return;
                }
                int callingUid = Binder.getCallingUid();
                boolean fromSystemUi = isSystemUiUid(callingUid);
                Object token = unwrapBinder(record);
                if (!TRACKER.shouldHandleSend(token, fromSystemUi)) {
                    return;
                }

                Object key = getObjectFieldSafe(record, "key");
                if (key == null) {
                    return;
                }
                String keyPkg = getStringFieldSafe(key, "packageName");
                int userId = SystemFreezeController.normalizeUserId(getIntFieldSafe(key, "userId", 0));
                Intent requestIntent = getIntentFieldSafe(key, "requestIntent");
                Intent fillInIntent = (intentArgIndex >= 0
                        && param.args != null
                        && intentArgIndex < param.args.length
                        && param.args[intentArgIndex] instanceof Intent)
                        ? (Intent) param.args[intentArgIndex]
                        : null;

                List<String> candidates = NotificationIntentTracker.collectTargetPackages(
                        keyPkg,
                        extractComponentPackage(requestIntent),
                        extractIntentPackage(requestIntent),
                        extractComponentPackage(fillInIntent),
                        extractIntentPackage(fillInIntent)
                );
                for (String target : candidates) {
                    if ("com.kooritea.fcmfix".equals(target) || "android".equals(target)) {
                        continue;
                    }
                    if (!targetIsAllow(target) || !targetIsSystemUnfreezeAllow(target)) {
                        continue;
                    }
                    long identity = Binder.clearCallingIdentity();
                    try {
                        unfreezeForNotificationClick(target, userId);
                    } finally {
                        Binder.restoreCallingIdentity(identity);
                    }
                }
            }
        });
    }

    private void unfreezeForNotificationClick(String target, int userId) {
        if (context == null) {
            return;
        }
        boolean[] hadPendingRefreeze = {false};
        SystemFreezeController.FreezeSnapshot snapshot = SystemFreezeController.unfreezeWithoutRefreeze(
                context,
                classLoader,
                target,
                userId,
                NotificationClickFix::printLog,
                hadPendingRefreeze
        );
        if (hadPendingRefreeze[0] && (snapshot == null || !snapshot.isFrozen())) {
            printLog("[notification-click] Cancelled pending refreeze for " + target + " (user " + userId + ")");
        }
        if (snapshot != null && snapshot.isFrozen()) {
            for (int poll = 0; poll < 5; poll++) {
                if (!SystemFreezeController.isStillFrozen(context, target, userId)) {
                    break;
                }
                try {
                    Thread.sleep(20);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            if (!SystemFreezeController.isStillFrozen(context, target, userId)) {
                printLog("[notification-click] Unfreeze completed for " + target + " (user " + userId + ")");
            } else {
                printLog("[notification-click] Unfreeze wait timed out: " + target + " (user " + userId + ")");
            }
        }
        OplusProxyFix.unfreeze(target);
    }

    private static void recordNotificationIntents(Notification notification, String ownerPkg) {
        if (notification == null) {
            return;
        }
        List<Object> clicks = new ArrayList<>(4);
        List<Object> deletes = new ArrayList<>(2);
        addTokenIfPresent(clicks, notification.contentIntent);
        addTokenIfPresent(clicks, notification.fullScreenIntent);
        if (notification.actions != null) {
            for (Notification.Action action : notification.actions) {
                if (action != null) {
                    addTokenIfPresent(clicks, action.actionIntent);
                }
            }
        }
        addTokenIfPresent(deletes, notification.deleteIntent);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                Notification.BubbleMetadata bubble = notification.getBubbleMetadata();
                if (bubble != null) {
                    addTokenIfPresent(clicks, bubble.getIntent());
                    addTokenIfPresent(deletes, bubble.getDeleteIntent());
                }
            } catch (Throwable ignored) {
            }
        }
        if (!clicks.isEmpty() || !deletes.isEmpty()) {
            TRACKER.recordNotification(ownerPkg, clicks, deletes);
        }
    }

    private static void addTokenIfPresent(List<Object> out, PendingIntent pendingIntent) {
        Object token = extractPendingIntentToken(pendingIntent);
        if (token != null) {
            out.add(token);
        }
    }

    private static Object extractPendingIntentToken(PendingIntent pendingIntent) {
        if (pendingIntent == null) {
            return null;
        }
        try {
            Method getTarget = pendingIntent.getClass().getMethod("getTarget");
            Object binder = unwrapBinder(getTarget.invoke(pendingIntent));
            if (binder != null) {
                return binder;
            }
        } catch (Throwable ignored) {
        }
        try {
            return unwrapBinder(XposedHelpers.getObjectField(pendingIntent, "mTarget"));
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Object unwrapBinder(Object target) {
        if (target == null) {
            return null;
        }
        if (target instanceof IBinder) {
            return target;
        }
        if (target instanceof IInterface) {
            return ((IInterface) target).asBinder();
        }
        return target;
    }

    private static boolean isSystemUiUid(int callingUid) {
        if (callingUid <= 0) {
            return false;
        }
        int appId = cachedSystemUiAppId;
        if (appId < 0 && context != null) {
            long identity = Binder.clearCallingIdentity();
            try {
                int uid = context.getPackageManager().getPackageUid("com.android.systemui", 0);
                if (uid > 0) {
                    appId = uid % USER_UID_RANGE;
                    cachedSystemUiAppId = appId;
                }
            } catch (Throwable ignored) {
            } finally {
                Binder.restoreCallingIdentity(identity);
            }
        }
        return appId >= 0 && (callingUid % USER_UID_RANGE) == appId;
    }

    private static int findParamIndex(Class<?>[] paramTypes, Class<?> expectedType) {
        if (paramTypes == null) {
            return -1;
        }
        for (int i = 0; i < paramTypes.length; i++) {
            if (paramTypes[i] == expectedType) {
                return i;
            }
        }
        return -1;
    }

    private static boolean isRecordCanceled(Object record) {
        Object value = getObjectFieldSafe(record, "canceled");
        return value instanceof Boolean && (Boolean) value;
    }

    private static Object getObjectFieldSafe(Object obj, String fieldName) {
        if (obj == null) {
            return null;
        }
        try {
            return XposedHelpers.getObjectField(obj, fieldName);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String getStringFieldSafe(Object obj, String fieldName) {
        Object value = getObjectFieldSafe(obj, fieldName);
        return value instanceof String ? (String) value : null;
    }

    private static int getIntFieldSafe(Object obj, String fieldName, int defaultValue) {
        Object value = getObjectFieldSafe(obj, fieldName);
        return value instanceof Integer ? (Integer) value : defaultValue;
    }

    private static Intent getIntentFieldSafe(Object obj, String fieldName) {
        Object value = getObjectFieldSafe(obj, fieldName);
        return value instanceof Intent ? (Intent) value : null;
    }

    private static String extractComponentPackage(Intent intent) {
        if (intent == null) {
            return null;
        }
        ComponentName component = intent.getComponent();
        return component != null ? component.getPackageName() : null;
    }

    private static String extractIntentPackage(Intent intent) {
        return intent != null ? intent.getPackage() : null;
    }
}
