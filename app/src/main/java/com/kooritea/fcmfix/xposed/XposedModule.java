package com.kooritea.fcmfix.xposed;

import android.annotation.SuppressLint;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Bundle;
import android.os.UserManager;
import android.util.Log;

import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;

import com.kooritea.fcmfix.libxposed.XC_MethodHook;
import com.kooritea.fcmfix.libxposed.XposedBridge;
import com.kooritea.fcmfix.libxposed.XposedHelpers;

import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

import static android.content.Context.NOTIFICATION_SERVICE;

import com.kooritea.fcmfix.util.FcmFixConfig;

public abstract class XposedModule {
    private static volatile String selfPackageName = "UNKNOWN";

    protected final ClassLoader classLoader;
    public static volatile Set<String> allowList = null;
    public static volatile Set<String> systemUnfreezeAllowList = null;
    static final String TAG = "FcmFix";
    private static final ConcurrentHashMap<String, Object> config = new ConcurrentHashMap<>();

    @SuppressLint("StaticFieldLeak")
    protected static volatile Context context = null;
    private static final CopyOnWriteArrayList<XposedModule> instances = new CopyOnWriteArrayList<>();
    private static boolean isInitReceiver = false;
    private static boolean isUnlockReceiverRegistered = false;
    private static volatile boolean isDetached = false;
    private static XC_MethodHook.Unhook contextHook = null;
    private static BroadcastReceiver updateConfigReceiver = null;
    private static BroadcastReceiver uninstallReceiver = null;
    private static SharedPreferences remotePreferences = null;
    private static SharedPreferences.OnSharedPreferenceChangeListener remotePrefsListener = null;
    private static volatile boolean isRemotePrefsListenerRegistered = false;
    private static Thread bootCompleteThread = null;
    public static volatile Boolean isBootComplete = false;
    private static final AtomicBoolean isLoadingConfig = new AtomicBoolean(false);
    private static final AtomicBoolean configReloadPending = new AtomicBoolean(false);

    private static final SharedPreferences.OnSharedPreferenceChangeListener onRemotePrefChanged = (sharedPreferences, key) -> {
        if (!isDetached) {
            onUpdateConfig();
        }
    };

    protected XposedModule(final ClassLoader classLoader) {
        this.classLoader = classLoader;
        if (isDetached) {
            return;
        }
        boolean shouldInitContext;
        synchronized (XposedModule.class) {
            instances.add(this);
            shouldInitContext = (instances.size() == 1 && context == null && contextHook == null);
        }
        if (shouldInitContext) {
            initContext(classLoader);
        } else {
            Context currentContext = context;
            if (currentContext != null && isUserUnlocked(currentContext)) {
                try {
                    onCanReadConfig();
                } catch (Throwable e) {
                    printLog(e.getMessage());
                }
            }
        }
    }

    public static void setSelfPackageName(String packageName) {
        selfPackageName = packageName;
    }

    private static boolean isUserUnlocked(Context targetContext) {
        UserManager userManager = targetContext.getSystemService(UserManager.class);
        return userManager != null && userManager.isUserUnlocked();
    }

    private static void initContext(final ClassLoader classLoader) {
        XC_MethodHook.Unhook hook = XposedHelpers.findAndHookMethod("android.content.ContextWrapper", classLoader, "attachBaseContext", Context.class, new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam methodHookParam) {
                boolean captured = false;
                Context currentContext;
                XC_MethodHook.Unhook hookToRemove = null;
                synchronized (XposedModule.class) {
                    if (isDetached) {
                        hookToRemove = contextHook;
                        contextHook = null;
                        currentContext = null;
                    } else if (context == null) {
                        context = (Context) methodHookParam.thisObject;
                        currentContext = context;
                        captured = true;
                        hookToRemove = contextHook;
                        contextHook = null;
                    } else {
                        currentContext = context;
                    }
                }
                if (hookToRemove != null) {
                    try {
                        hookToRemove.unhook();
                    } catch (Throwable ignored) {
                    }
                }
                if (!captured || currentContext == null) {
                    return;
                }
                if (isUserUnlocked(currentContext)) {
                    callAllOnCanReadConfig();
                } else {
                    registerUnlockReceiver(currentContext);
                }
            }
        });
        synchronized (XposedModule.class) {
            if (isDetached || context != null) {
                hook.unhook();
            } else {
                contextHook = hook;
            }
        }
    }

    private static void registerUnlockReceiver(Context currentContext) {
        synchronized (XposedModule.class) {
            if (isDetached || isUnlockReceiverRegistered || currentContext == null) {
                return;
            }
            IntentFilter userUnlockIntentFilter = new IntentFilter();
            userUnlockIntentFilter.addAction(Intent.ACTION_USER_UNLOCKED);
            currentContext.registerReceiver(unlockBroadcastReceive, userUnlockIntentFilter);
            isUnlockReceiverRegistered = true;
        }
    }

    private static void unregisterUnlockReceiver() {
        Context currentContext;
        boolean shouldUnregister;
        synchronized (XposedModule.class) {
            currentContext = context;
            shouldUnregister = isUnlockReceiverRegistered;
            isUnlockReceiverRegistered = false;
        }
        if (currentContext != null && shouldUnregister) {
            try {
                currentContext.unregisterReceiver(unlockBroadcastReceive);
            } catch (Throwable ignored) {
            }
        }
    }

    private static void callAllOnCanReadConfig() {
        if (isDetached) {
            return;
        }
        initReceiver();
        if ("android".equals(getSelfPackageName())) {
            Thread thread = new Thread(() -> {
                try {
                    Thread.sleep(60000);
                    if (!isDetached) {
                        isBootComplete = true;
                        printLog("Boot Complete");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } catch (Throwable e) {
                    printLog(e.getMessage());
                } finally {
                    synchronized (XposedModule.class) {
                        if (bootCompleteThread == Thread.currentThread()) {
                            bootCompleteThread = null;
                        }
                    }
                }
            });
            synchronized (XposedModule.class) {
                if (!isDetached) {
                    bootCompleteThread = thread;
                    thread.start();
                }
            }
        } else {
            isBootComplete = true;
        }
        for (XposedModule instance : instances) {
            if (isDetached) {
                break;
            }
            try {
                instance.onCanReadConfig();
            } catch (Throwable e) {
                printLog(e.getMessage());
            }
        }
    }

    /**
     * On-demand teardown for listeners, receivers, and hook handles held by XposedModule/XposedBridge.
     * Safe to call multiple times from any thread.
     */
    public static void detach() {
        detach(true);
    }

    /**
     * On-demand teardown for receivers and RemotePreferences listeners, and optionally all active hooks.
     * Pass {@code false} to keep already-installed hooks and {@link #isBootComplete} active.
     */
    public static void detach(boolean unhookAll) {
        Context currentContext;
        XC_MethodHook.Unhook hookToRemove;
        BroadcastReceiver configReceiverToRemove;
        BroadcastReceiver uninstallReceiverToRemove;
        SharedPreferences prefsToDetach;
        SharedPreferences.OnSharedPreferenceChangeListener listenerToRemove;
        boolean unregisterUnlock;
        Thread bootThreadToInterrupt;

        synchronized (XposedModule.class) {
            isDetached = true;
            configReloadPending.set(false);
            currentContext = context;
            context = null;

            hookToRemove = contextHook;
            contextHook = null;

            configReceiverToRemove = updateConfigReceiver;
            updateConfigReceiver = null;

            uninstallReceiverToRemove = uninstallReceiver;
            uninstallReceiver = null;

            isInitReceiver = false;

            prefsToDetach = remotePreferences;
            remotePreferences = null;
            listenerToRemove = remotePrefsListener;
            remotePrefsListener = null;
            isRemotePrefsListenerRegistered = false;

            unregisterUnlock = isUnlockReceiverRegistered;
            isUnlockReceiverRegistered = false;

            bootThreadToInterrupt = bootCompleteThread;
            bootCompleteThread = null;

            if (unhookAll) {
                isBootComplete = false;
            }

            instances.clear();
        }

        if (bootThreadToInterrupt != null) {
            bootThreadToInterrupt.interrupt();
        }
        if (hookToRemove != null) {
            try {
                hookToRemove.unhook();
            } catch (Throwable ignored) {
            }
        }
        if (prefsToDetach != null && listenerToRemove != null) {
            try {
                prefsToDetach.unregisterOnSharedPreferenceChangeListener(listenerToRemove);
            } catch (Throwable ignored) {
            }
        }
        if (currentContext != null) {
            if (unregisterUnlock) {
                try {
                    currentContext.unregisterReceiver(unlockBroadcastReceive);
                } catch (Throwable ignored) {
                }
            }
            if (configReceiverToRemove != null) {
                try {
                    currentContext.unregisterReceiver(configReceiverToRemove);
                } catch (Throwable ignored) {
                }
            }
            if (uninstallReceiverToRemove != null) {
                try {
                    currentContext.unregisterReceiver(uninstallReceiverToRemove);
                } catch (Throwable ignored) {
                }
            }
        }
        if (unhookAll) {
            XposedBridge.unhookAll();
        }
    }

    protected static boolean isDetached() {
        return isDetached;
    }

    protected void onCanReadConfig() throws Throwable {
    }

    protected static void printLog(String text) {
        printLog(text, false);
    }

    protected static void printLog(String text, Boolean isDiagnosticsLog) {
        Log.d(TAG, text);
        XposedBridge.log("[fcmfix] [" + getSelfPackageName() + "]" + text);
    }

    protected void checkUserDeviceUnlockAndUpdateConfig() {
        Context currentContext = context;
        if (!isDetached && currentContext != null && isUserUnlocked(currentContext)) {
            try {
                onUpdateConfig();
            } catch (Throwable e) {
                printLog("更新配置文件失败: " + e.getMessage());
            }
        }
    }

    private static final BroadcastReceiver unlockBroadcastReceive = new BroadcastReceiver() {
        public void onReceive(Context _context, Intent intent) {
            String action = intent.getAction();
            if (Intent.ACTION_USER_UNLOCKED.equals(action)) {
                unregisterUnlockReceiver();
                if (!isDetached) {
                    callAllOnCanReadConfig();
                }
            }
        }
    };

    protected boolean targetIsAllow(String packageName) {
        if (config.get("init") == null) {
            this.checkUserDeviceUnlockAndUpdateConfig();
        }
        if ("com.kooritea.fcmfix".equals(packageName)) {
            return true;
        }
        Set<String> currentAllowList = allowList;
        if (currentAllowList != null) {
            return currentAllowList.contains(packageName);
        }
        return false;
    }

    protected boolean targetIsSystemUnfreezeAllow(String packageName) {
        if (config.get("init") == null) {
            this.checkUserDeviceUnlockAndUpdateConfig();
        }
        if (packageName == null) {
            return false;
        }
        Set<String> currentSystemList = systemUnfreezeAllowList;
        return currentSystemList != null && currentSystemList.contains(packageName);
    }

    protected boolean getBooleanConfig(String key, boolean defaultValue) {
        if (config.get("init") == null) {
            this.checkUserDeviceUnlockAndUpdateConfig();
        }
        if (config.get("init") == null) {
            return defaultValue;
        }
        Object value = config.get(key);
        return value instanceof Boolean ? (Boolean) value : defaultValue;
    }

    protected int getIntConfig(String key, int defaultValue) {
        if (config.get("init") == null) {
            this.checkUserDeviceUnlockAndUpdateConfig();
        }
        if (config.get("init") == null) {
            return defaultValue;
        }
        Object value = config.get(key);
        return value instanceof Integer ? (Integer) value : defaultValue;
    }

    protected static void onUpdateConfig() {
        if (isDetached) {
            return;
        }
        configReloadPending.set(true);
        if (!isLoadingConfig.compareAndSet(false, true)) {
            return;
        }
        try {
            new Thread(() -> {
                while (true) {
                    try {
                        while (!isDetached && configReloadPending.getAndSet(false)) {
                            loadConfigOnce();
                        }
                    } finally {
                        isLoadingConfig.set(false);
                    }
                    if (isDetached || !configReloadPending.get() || !isLoadingConfig.compareAndSet(false, true)) {
                        break;
                    }
                }
            }).start();
        } catch (Throwable e) {
            isLoadingConfig.set(false);
            printLog("启动配置读取线程失败: " + e.getMessage());
        }
    }

    private static void loadConfigOnce() {
        try {
            if (isDetached) {
                return;
            }
            if (!isRemotePrefsListenerRegistered) {
                initRemotePreferencesListener();
            }
            SharedPreferences prefs = XposedBridge.getRemotePreferences(FcmFixConfig.PREF_NAME);
            if (prefs == null) {
                throw new IllegalStateException("remotePreferences 不可用");
            }
            if (isDetached) {
                return;
            }
            Set<String> loadedAllow = prefs.getStringSet(FcmFixConfig.KEY_ALLOW_LIST, null);
            if (loadedAllow != null) {
                allowList = Collections.unmodifiableSet(new HashSet<>(loadedAllow));
            } else if (allowList == null) {
                allowList = Collections.emptySet();
            }
            Set<String> loadedSystemUnfreeze = prefs.getStringSet(FcmFixConfig.KEY_SYSTEM_UNFREEZE_ALLOW_LIST, null);
            if (loadedSystemUnfreeze != null) {
                systemUnfreezeAllowList = Collections.unmodifiableSet(new HashSet<>(loadedSystemUnfreeze));
            } else if (systemUnfreezeAllowList == null) {
                systemUnfreezeAllowList = Collections.emptySet();
            }
            if ("android".equals(getSelfPackageName())) {
                printLog("[Modern Xposed API]onUpdateConfig allowList size: " + allowList.size()
                        + ", systemUnfreezeAllowList size: " + systemUnfreezeAllowList.size());
            }
            config.put(FcmFixConfig.KEY_DISABLE_AUTO_CLEAN_NOTIFICATION,
                    prefs.getBoolean(FcmFixConfig.KEY_DISABLE_AUTO_CLEAN_NOTIFICATION, false));
            config.put(FcmFixConfig.KEY_INCLUDE_ICEBOX_DISABLE_APP,
                    prefs.getBoolean(FcmFixConfig.KEY_INCLUDE_ICEBOX_DISABLE_APP, false));
            config.put(FcmFixConfig.KEY_NO_RESPONSE_NOTIFICATION,
                    prefs.getBoolean(FcmFixConfig.KEY_NO_RESPONSE_NOTIFICATION, false));
            config.put(FcmFixConfig.KEY_ENABLE_SYSTEM_FROZEN_APP,
                    prefs.getBoolean(FcmFixConfig.KEY_ENABLE_SYSTEM_FROZEN_APP, FcmFixConfig.DEFAULT_ENABLE_SYSTEM_FROZEN_APP));
            config.put(FcmFixConfig.KEY_SYSTEM_REFREEZE_DELAY_SECONDS,
                    FcmFixConfig.clampRefreezeDelaySeconds(
                            prefs.getInt(FcmFixConfig.KEY_SYSTEM_REFREEZE_DELAY_SECONDS, FcmFixConfig.DEFAULT_REFREEZE_DELAY_SECONDS)));
            config.put(FcmFixConfig.KEY_INIT, true);
        } catch (Throwable e) {
            printLog("通过现代Xposed API读取配置失败: " + e.getMessage());
        }
    }

    private static synchronized void initRemotePreferencesListener() {
        if (isDetached || isRemotePrefsListenerRegistered) {
            return;
        }
        try {
            SharedPreferences prefs = XposedBridge.getRemotePreferences(FcmFixConfig.PREF_NAME);
            if (prefs == null) {
                printLog("RemotePreferences 暂不可用，保留广播兜底");
                return;
            }
            prefs.registerOnSharedPreferenceChangeListener(onRemotePrefChanged);
            remotePreferences = prefs;
            remotePrefsListener = onRemotePrefChanged;
            isRemotePrefsListenerRegistered = true;
            printLog("已注册 RemotePreferences 变更监听");
        } catch (Throwable e) {
            printLog("注册 RemotePreferences 变更监听失败，保留广播兜底: " + e.getMessage());
        }
    }

    private static void onUninstallFcmfix() {
        Context currentContext = context;
        if (currentContext == null) {
            return;
        }
        NotificationManager notificationManager = (NotificationManager) currentContext.getSystemService(NOTIFICATION_SERVICE);
        if (notificationManager == null) {
            return;
        }
        NotificationChannel channel = notificationManager.getNotificationChannel("fcmfix");
        if (channel != null) {
            notificationManager.deleteNotificationChannel(channel.getId());
        }
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    private static synchronized void initReceiver() {
        if (!isDetached && !isInitReceiver && context != null) {
            isInitReceiver = true;

            initRemotePreferencesListener();

            BroadcastReceiver configReceiver = new BroadcastReceiver() {
                public void onReceive(Context context, Intent intent) {
                    String action = intent.getAction();
                    if (!isDetached && FcmFixConfig.ACTION_UPDATE_CONFIG.equals(action)) {
                        onUpdateConfig();
                    }
                }
            };
            IntentFilter updateConfigIntentFilter = new IntentFilter();
            updateConfigIntentFilter.addAction(FcmFixConfig.ACTION_UPDATE_CONFIG);
            if (Build.VERSION.SDK_INT >= 34) {
                context.registerReceiver(configReceiver, updateConfigIntentFilter, Context.RECEIVER_EXPORTED);
            } else {
                context.registerReceiver(configReceiver, updateConfigIntentFilter);
            }
            updateConfigReceiver = configReceiver;

            BroadcastReceiver packageRemovedReceiver = new BroadcastReceiver() {
                public void onReceive(Context context, Intent intent) {
                    if (isDetached) {
                        return;
                    }
                    String action = intent.getAction();
                    if (Intent.ACTION_PACKAGE_REMOVED.equals(action)
                            && intent.getData() != null
                            && "com.kooritea.fcmfix".equals(intent.getData().getSchemeSpecificPart())) {
                        Bundle extras = intent.getExtras();
                        if (extras != null && extras.containsKey(Intent.EXTRA_REPLACING) && extras.getBoolean(Intent.EXTRA_REPLACING)) {
                            return;
                        }
                        onUninstallFcmfix();
                        if ("android".equals(getSelfPackageName())) {
                            printLog("Fcmfix已卸载，重启后停止生效。");
                        }
                    }
                }
            };
            IntentFilter unInstallIntentFilter = new IntentFilter();
            unInstallIntentFilter.addAction(Intent.ACTION_PACKAGE_REMOVED);
            unInstallIntentFilter.addDataScheme("package");
            context.registerReceiver(packageRemovedReceiver, unInstallIntentFilter);
            uninstallReceiver = packageRemovedReceiver;
        }
    }

    protected void sendNotification(String title) {
        sendNotification(title, null, null);
    }

    protected void sendNotification(String title, String content) {
        sendNotification(title, content, null);
    }

    @SuppressLint("MissingPermission")
    protected void sendNotification(String title, String content, PendingIntent pendingIntent) {
        printLog(title, false);
        title = "[fcmfix]" + title;
        NotificationManagerCompat notificationManager = NotificationManagerCompat.from(context);
        this.createFcmfixChannel(notificationManager);
        NotificationCompat.Builder notification = new NotificationCompat.Builder(context, "fcmfix")
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(title)
                .setContentText(content)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT);
        if (pendingIntent != null) {
            notification.setContentIntent(pendingIntent).setAutoCancel(true);
        }
        notificationManager.notify((int) System.currentTimeMillis(), notification.build());
    }

    protected void createFcmfixChannel(NotificationManagerCompat notificationManager) {
        if (notificationManager.getNotificationChannel("fcmfix") == null) {
            NotificationChannel channel = new NotificationChannel("fcmfix", "fcmfix", NotificationManager.IMPORTANCE_HIGH);
            channel.setDescription("[xposed] fcmfix");
            notificationManager.createNotificationChannel(channel);
        }
    }

    protected boolean isFCMAction(String action) {
        return action != null && (action.endsWith(".android.c2dm.intent.RECEIVE") ||
                "com.google.firebase.MESSAGING_EVENT".equals(action) ||
                "com.google.firebase.INSTANCE_ID_EVENT".equals(action));
    }

    protected boolean isFCMIntent(Intent intent) {
        String action = intent.getAction();
        return isFCMAction(action);
    }

    protected static String getSelfPackageName() {
        return selfPackageName;
    }
}
