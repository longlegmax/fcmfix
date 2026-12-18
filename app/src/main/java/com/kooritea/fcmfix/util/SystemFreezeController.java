package com.kooritea.fcmfix.util;

import android.annotation.SuppressLint;
import android.app.ActivityManager;
import android.app.AppOpsManager;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PersistableBundle;
import android.os.PowerManager;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

/**
 * Pure system_server controller for silent detection, unfreezing, and foreground-guarded
 * delayed re-freezing of Disabled, Hidden, and Suspended packages.
 */
public final class SystemFreezeController {

    public interface LogSink {
        void log(String message);
    }

    public static final class FreezeSnapshot {
        public final String packageName;
        public final int userId;
        public final FreezeStateHelper.AppFreezeState state;
        public final List<String> suspendingPackages;
        public final int previousRunAnyInBgMode;

        public FreezeSnapshot(
                String packageName,
                int userId,
                FreezeStateHelper.AppFreezeState state,
                List<String> suspendingPackages,
                int previousRunAnyInBgMode
        ) {
            this.packageName = packageName;
            this.userId = userId;
            this.state = state;
            this.suspendingPackages = Collections.unmodifiableList(new ArrayList<>(suspendingPackages));
            this.previousRunAnyInBgMode = previousRunAnyInBgMode;
        }

        public boolean isFrozen() {
            return state != null && state.isFrozen();
        }
    }

    private static final String[] FALLBACK_SUSPENDING_PACKAGES = {
            "com.aistra.hail",
            "com.android.shell",
            "com.rosan.dhizuku",
            "com.oasisfeng.island",
            "com.oasisfeng.island.fdroid",
            "com.catchingnow.icebox",
            "android",
            "com.android.settings"
    };

    private static final ConcurrentHashMap<String, Object> PACKAGE_LOCKS = new ConcurrentHashMap<>();
    private static final ScheduledExecutorService SCHEDULER = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "fcmfix-refreeze");
        thread.setDaemon(true);
        return thread;
    });

    private static volatile Context appContext;
    private static volatile LogSink activeLogger;
    private static volatile ClassLoader systemClassLoader;
    private static volatile Object cachedIPackageManager;
    private static volatile Object cachedIAppOpsService;
    private static volatile Integer cachedRunAnyInBgOp;

    private static final RefreezeScheduleCore<FreezeSnapshot> SCHEDULE_CORE = new RefreezeScheduleCore<>(
            (key, task, delay, unit) -> SCHEDULER.schedule(() -> {
                synchronized (getPackageLock(key)) {
                    task.run();
                }
            }, delay, unit),
            new RefreezeScheduleCore.RefreezeHandler<FreezeSnapshot>() {
                @Override
                public boolean isInForeground(String key) {
                    Context ctx = appContext;
                    if (ctx == null) {
                        return false;
                    }
                    int sep = key.indexOf(':');
                    if (sep <= 0) {
                        return false;
                    }
                    int uid = parseUserId(key.substring(0, sep));
                    String pkg = key.substring(sep + 1);
                    return isPackageInForeground(ctx, pkg, uid);
                }

                @Override
                public void onRefreeze(String key, FreezeSnapshot snapshot) {
                    Context ctx = appContext;
                    LogSink logger = activeLogger;
                    if (ctx == null || snapshot == null) {
                        return;
                    }
                    boolean ok = refreeze(ctx, snapshot, logger);
                    log(logger, "[system-freeze] Delayed refreeze " + snapshot.packageName
                            + " (user " + snapshot.userId + ", " + snapshot.state.formatStateLabel()
                            + "): " + (ok ? "ok" : "partial/failed"));
                }

                @Override
                public void onSkipForeground(String key, FreezeSnapshot snapshot) {
                    LogSink logger = activeLogger;
                    if (snapshot != null) {
                        log(logger, "[system-freeze] Skip delayed refreeze (app in foreground): "
                                + snapshot.packageName + " (user " + snapshot.userId + ")");
                    }
                }
            }
    );

    private SystemFreezeController() {
    }

    public static String keyOf(String packageName, int userId) {
        return normalizeUserId(userId) + ":" + packageName;
    }

    public static Object getPackageLock(String key) {
        return PACKAGE_LOCKS.computeIfAbsent(key, k -> new Object());
    }

    public static int normalizeUserId(int userId) {
        return userId < 0 ? 0 : userId;
    }

    private static int parseUserId(String value) {
        try {
            return Integer.parseInt(value);
        } catch (Throwable ignored) {
            return 0;
        }
    }

    public static boolean extendPendingRefreeze(String packageName, int userId, int delaySeconds) {
        return SCHEDULE_CORE.extendIfPending(keyOf(packageName, userId), delaySeconds);
    }

    /**
     * Cancels any pending delayed re-freeze for the given package and user.
     */
    public static boolean cancelPendingRefreeze(String packageName, int userId) {
        return SCHEDULE_CORE.clear(keyOf(packageName, userId));
    }

    /**
     * Atomically cancels any pending delayed re-freeze and, if the package is currently frozen,
     * silently unfreezes it without scheduling a subsequent delayed re-freeze.
     */
    public static FreezeSnapshot unfreezeWithoutRefreeze(
            Context context,
            ClassLoader classLoader,
            String packageName,
            int userId,
            LogSink logger,
            boolean[] hadPendingOut
    ) {
        if (context == null || packageName == null || packageName.isEmpty()) {
            return null;
        }
        int normalizedUserId = normalizeUserId(userId);
        String key = keyOf(packageName, normalizedUserId);
        synchronized (getPackageLock(key)) {
            boolean hadPending = SCHEDULE_CORE.clear(key);
            if (hadPendingOut != null && hadPendingOut.length > 0) {
                hadPendingOut[0] = hadPending;
            }
            FreezeSnapshot snapshot = captureFreezeSnapshot(context, packageName, normalizedUserId);
            if (!snapshot.isFrozen()) {
                return snapshot;
            }
            log(logger, "[notification-click] Unfreezing " + packageName + " (" + snapshot.state.formatStateLabel() + ")");
            return unfreeze(context, classLoader, snapshot, logger);
        }
    }

    public static void scheduleDelayedRefreeze(
            Context context,
            ClassLoader classLoader,
            FreezeSnapshot snapshot,
            int delaySeconds,
            LogSink logger
    ) {
        appContext = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        if (classLoader != null) {
            systemClassLoader = classLoader;
        }
        if (logger != null) {
            activeLogger = logger;
        }
        SCHEDULE_CORE.scheduleOrExtend(keyOf(snapshot.packageName, snapshot.userId), snapshot, delaySeconds);
        log(logger, "[system-freeze] Scheduled delayed refreeze for " + snapshot.packageName
                + " in " + FcmFixConfig.clampRefreezeDelaySeconds(delaySeconds) + "s");
    }

    public static FreezeSnapshot captureFreezeSnapshot(Context context, String packageName, int userId) {
        int normalizedUserId = normalizeUserId(userId);
        ApplicationInfo appInfo = getApplicationInfoAsUser(context, packageName, FreezeStateHelper.QUERY_ALL_FLAGS, normalizedUserId);
        if (appInfo == null) {
            return new FreezeSnapshot(
                    packageName,
                    normalizedUserId,
                    new FreezeStateHelper.AppFreezeState(false, false, PackageManager.COMPONENT_ENABLED_STATE_DEFAULT, false, false),
                    Collections.emptyList(),
                    -1
            );
        }
        boolean flagInstalled = (appInfo.flags & ApplicationInfo.FLAG_INSTALLED) != 0;
        boolean hidden = FreezeStateHelper.isApplicationHidden(
                normalizedUserId == 0 ? context.getPackageManager() : null,
                appInfo,
                flagInstalled
        );
        if (!hidden && normalizedUserId != 0) {
            hidden = getApplicationHiddenAsUser(packageName, normalizedUserId);
        }
        boolean suspended = (appInfo.flags & ApplicationInfo.FLAG_SUSPENDED) != 0;
        int enabledSetting = getApplicationEnabledSettingAsUser(context, packageName, normalizedUserId);
        FreezeStateHelper.AppFreezeState freezeState = FreezeStateHelper.computeFreezeState(
                flagInstalled,
                appInfo.enabled,
                enabledSetting,
                hidden,
                suspended
        );
        int runAnyBgMode = -1;
        if (suspended) {
            runAnyBgMode = readRunAnyInBackgroundMode(appInfo.uid, packageName);
        }
        return new FreezeSnapshot(
                packageName,
                normalizedUserId,
                freezeState,
                Collections.emptyList(),
                runAnyBgMode
        );
    }

    public static FreezeSnapshot unfreeze(Context context, ClassLoader classLoader, FreezeSnapshot snapshot, LogSink logger) {
        if (classLoader != null) {
            systemClassLoader = classLoader;
        }
        if (snapshot == null || !snapshot.isFrozen()) {
            return snapshot;
        }
        String pkg = snapshot.packageName;
        int userId = snapshot.userId;
        List<String> discoveredSuspenders = new ArrayList<>();

        if (snapshot.state.hidden) {
            boolean unhidden = setApplicationHiddenAsUser(pkg, false, userId, logger);
            log(logger, "[system-freeze] Unhide " + pkg + " (user " + userId + "): " + unhidden);
        }
        if (snapshot.state.disabled) {
            boolean enabled = setApplicationEnabledSettingAsUser(
                    context,
                    pkg,
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                    0,
                    userId,
                    logger
            );
            log(logger, "[system-freeze] Enable " + pkg + " (user " + userId + "): " + enabled);
        }
        if (snapshot.state.suspended) {
            discoveredSuspenders.addAll(unsuspendPackage(context, classLoader, pkg, userId, logger));
            if (snapshot.previousRunAnyInBgMode == AppOpsManager.MODE_IGNORED) {
                ApplicationInfo info = getApplicationInfoAsUser(context, pkg, FreezeStateHelper.QUERY_ALL_FLAGS, userId);
                if (info != null) {
                    setRunAnyInBackgroundMode(info.uid, pkg, AppOpsManager.MODE_ALLOWED, logger);
                }
            }
        }
        return new FreezeSnapshot(
                pkg,
                userId,
                snapshot.state,
                discoveredSuspenders,
                snapshot.previousRunAnyInBgMode
        );
    }

    public static boolean refreeze(Context context, FreezeSnapshot snapshot, LogSink logger) {
        if (snapshot == null || !snapshot.isFrozen()) {
            return true;
        }
        String pkg = snapshot.packageName;
        int userId = snapshot.userId;
        boolean allOk = true;

        if (snapshot.state.suspended) {
            boolean suspendedOk = resuspendPackage(pkg, userId, snapshot.suspendingPackages, logger);
            allOk &= suspendedOk;
            if (snapshot.previousRunAnyInBgMode == AppOpsManager.MODE_IGNORED) {
                ApplicationInfo info = getApplicationInfoAsUser(context, pkg, FreezeStateHelper.QUERY_ALL_FLAGS, userId);
                if (info != null) {
                    allOk &= setRunAnyInBackgroundMode(info.uid, pkg, AppOpsManager.MODE_IGNORED, logger);
                }
            }
        }
        if (snapshot.state.disabled) {
            int targetState = snapshot.state.enabledSetting;
            if (targetState != PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                    && targetState != PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER
                    && targetState != PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED) {
                targetState = PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER;
            }
            allOk &= setApplicationEnabledSettingAsUser(context, pkg, targetState, 0, userId, logger);
        }
        if (snapshot.state.hidden) {
            allOk &= setApplicationHiddenAsUser(pkg, true, userId, logger);
        }
        return allOk;
    }

    public static boolean isStillFrozen(Context context, String packageName, int userId) {
        FreezeSnapshot current = captureFreezeSnapshot(context, packageName, userId);
        return current.isFrozen();
    }

    public static boolean isPackageInForeground(Context context, String packageName, int userId) {
        try {
            ActivityManager am = context.getSystemService(ActivityManager.class);
            PowerManager pm = context.getSystemService(PowerManager.class);
            boolean interactive = pm == null || pm.isInteractive();
            if (am != null) {
                List<ActivityManager.RunningAppProcessInfo> procs = am.getRunningAppProcesses();
                if (procs != null) {
                    for (ActivityManager.RunningAppProcessInfo proc : procs) {
                        if (proc == null || proc.pkgList == null) {
                            continue;
                        }
                        if ((proc.uid / 100000) != userId) {
                            continue;
                        }
                        for (String p : proc.pkgList) {
                            if (packageName.equals(p)) {
                                if (proc.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND) {
                                    return true;
                                }
                                if (interactive && proc.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE) {
                                    return true;
                                }
                            }
                        }
                    }
                }
                if (userId == 0) {
                    Method getPackageImportance = findMethod(ActivityManager.class, "getPackageImportance", String.class);
                    if (getPackageImportance != null) {
                        Object result = getPackageImportance.invoke(am, packageName);
                        if (result instanceof Integer) {
                            int importance = (Integer) result;
                            if (importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND) {
                                return true;
                            }
                            if (interactive && importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE) {
                                return true;
                            }
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    @SuppressLint("PrivateApi")
    private static Object getIPackageManager() {
        Object cached = cachedIPackageManager;
        if (cached != null) {
            return cached;
        }
        try {
            Class<?> atClass = Class.forName("android.app.ActivityThread");
            Object pm = atClass.getMethod("getPackageManager").invoke(null);
            if (pm != null) {
                cachedIPackageManager = pm;
                return pm;
            }
        } catch (Throwable ignored) {
        }
        try {
            Class<?> smClass = Class.forName("android.os.ServiceManager");
            IBinder binder = (IBinder) smClass.getMethod("getService", String.class).invoke(null, "package");
            if (binder != null) {
                Class<?> stubClass = Class.forName("android.content.pm.IPackageManager$Stub");
                Object pm = stubClass.getMethod("asInterface", IBinder.class).invoke(null, binder);
                cachedIPackageManager = pm;
                return pm;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static ApplicationInfo getApplicationInfoAsUser(Context context, String pkg, long flags, int userId) {
        Object iPm = getIPackageManager();
        if (iPm != null) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    Method m = findMethod(iPm.getClass(), "getApplicationInfo", String.class, long.class, int.class);
                    if (m != null) {
                        return (ApplicationInfo) m.invoke(iPm, pkg, flags, userId);
                    }
                }
                Method mInt = findMethod(iPm.getClass(), "getApplicationInfo", String.class, int.class, int.class);
                if (mInt != null) {
                    return (ApplicationInfo) mInt.invoke(iPm, pkg, (int) flags, userId);
                }
            } catch (Throwable ignored) {
            }
        }
        if (userId == 0 && context != null) {
            try {
                return context.getPackageManager().getApplicationInfo(pkg, (int) flags);
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static int getApplicationEnabledSettingAsUser(Context context, String pkg, int userId) {
        Object iPm = getIPackageManager();
        if (iPm != null) {
            try {
                Method m = findMethod(iPm.getClass(), "getApplicationEnabledSetting", String.class, int.class);
                if (m != null) {
                    Object res = m.invoke(iPm, pkg, userId);
                    if (res instanceof Integer) {
                        return (Integer) res;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        if (userId == 0 && context != null) {
            try {
                return context.getPackageManager().getApplicationEnabledSetting(pkg);
            } catch (Throwable ignored) {
            }
        }
        return PackageManager.COMPONENT_ENABLED_STATE_DEFAULT;
    }

    private static boolean setApplicationEnabledSettingAsUser(
            Context context,
            String pkg,
            int newState,
            int flags,
            int userId,
            LogSink logger
    ) {
        Object iPm = getIPackageManager();
        if (iPm != null) {
            try {
                Method m5 = findMethod(
                        iPm.getClass(),
                        "setApplicationEnabledSetting",
                        String.class, int.class, int.class, int.class, String.class
                );
                if (m5 != null) {
                    m5.invoke(iPm, pkg, newState, flags, userId, "android");
                    return true;
                }
            } catch (Throwable e) {
                log(logger, "[system-freeze] setApplicationEnabledSettingAsUser error: " + e.getMessage());
            }
        }
        if (userId == 0 && context != null) {
            try {
                context.getPackageManager().setApplicationEnabledSetting(pkg, newState, flags);
                return true;
            } catch (Throwable e) {
                log(logger, "[system-freeze] PackageManager.setApplicationEnabledSetting error: " + e.getMessage());
            }
        }
        return false;
    }

    private static boolean getApplicationHiddenAsUser(String pkg, int userId) {
        Object iPm = getIPackageManager();
        if (iPm == null) {
            return false;
        }
        try {
            Method m = findMethod(iPm.getClass(), "getApplicationHiddenSettingAsUser", String.class, int.class);
            if (m != null) {
                Object res = m.invoke(iPm, pkg, userId);
                return res instanceof Boolean && (Boolean) res;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static boolean setApplicationHiddenAsUser(String pkg, boolean hidden, int userId, LogSink logger) {
        Object iPm = getIPackageManager();
        if (iPm == null) {
            return false;
        }
        try {
            Method m = findMethod(iPm.getClass(), "setApplicationHiddenSettingAsUser", String.class, boolean.class, int.class);
            if (m != null) {
                Object res = m.invoke(iPm, pkg, hidden, userId);
                return res instanceof Boolean && (Boolean) res;
            }
        } catch (Throwable e) {
            log(logger, "[system-freeze] setApplicationHiddenAsUser(" + hidden + ") error: " + e.getMessage());
        }
        return false;
    }

    private static List<String> unsuspendPackage(Context context, ClassLoader classLoader, String pkg, int userId, LogSink logger) {
        Set<String> effectiveCallers = new LinkedHashSet<>();
        ClassLoader cl = classLoader != null ? classLoader : systemClassLoader;
        List<String> candidates = new ArrayList<>(inspectSuspendingPackagesInternal(cl, pkg, userId));
        for (String fallback : FALLBACK_SUSPENDING_PACKAGES) {
            if (!candidates.contains(fallback)) {
                candidates.add(fallback);
            }
        }

        // Strategy 1: invoke SuspendPackageHelper.setPackagesSuspended directly in system_server (bypasses IPC caller UID checks).
        for (String caller : candidates) {
            if (!isPackageFlagSuspended(context, pkg, userId)) {
                break;
            }
            if (invokeSuspendPackageHelper(cl, pkg, false, caller, userId, logger)) {
                effectiveCallers.add(caller);
            }
        }

        // Strategy 2: fallback to IPackageManager.setPackagesSuspendedAsUser.
        Object iPm = getIPackageManager();
        if (iPm != null) {
            for (String caller : candidates) {
                if (!isPackageFlagSuspended(context, pkg, userId)) {
                    break;
                }
                if (invokeSetPackagesSuspended(iPm, pkg, false, caller, userId, logger)) {
                    effectiveCallers.add(caller);
                }
            }
        }

        if (isPackageFlagSuspended(context, pkg, userId)) {
            log(logger, "[system-freeze] Unsuspend " + pkg + " could not clear FLAG_SUSPENDED");
        } else {
            log(logger, "[system-freeze] Unsuspend " + pkg + " succeeded via " + effectiveCallers);
        }
        return new ArrayList<>(effectiveCallers);
    }

    private static boolean resuspendPackage(
            String pkg,
            int userId,
            List<String> recordedSuspenders,
            LogSink logger
    ) {
        List<String> targets = recordedSuspenders != null && !recordedSuspenders.isEmpty()
                ? recordedSuspenders
                : Collections.singletonList("android");
        ClassLoader cl = systemClassLoader;
        Object iPm = getIPackageManager();
        boolean anyOk = false;
        for (String caller : targets) {
            if (invokeSuspendPackageHelper(cl, pkg, true, caller, userId, logger)) {
                anyOk = true;
                continue;
            }
            if (iPm != null && invokeSetPackagesSuspended(iPm, pkg, true, caller, userId, logger)) {
                anyOk = true;
            }
        }
        return anyOk;
    }

    private static List<String> inspectSuspendingPackagesInternal(ClassLoader classLoader, String pkg, int userId) {
        List<String> result = new ArrayList<>();
        if (classLoader == null) {
            return result;
        }
        try {
            Object pmi = getPackageManagerInternal(classLoader);
            if (pmi == null) {
                return result;
            }
            Method getState = findMethod(pmi.getClass(), "getPackageStateInternal", String.class);
            if (getState == null) {
                return result;
            }
            Object pkgState = getState.invoke(pmi, pkg);
            if (pkgState == null) {
                return result;
            }
            Method getUserState = findMethod(pkgState.getClass(), "getUserStateOrDefault", int.class);
            if (getUserState == null) {
                return result;
            }
            Object userState = getUserState.invoke(pkgState, userId);
            if (userState == null) {
                return result;
            }
            Method getSuspendParams = findMethod(userState.getClass(), "getSuspendParams");
            if (getSuspendParams == null) {
                return result;
            }
            Object suspendMap = getSuspendParams.invoke(userState);
            if (suspendMap instanceof Map<?, ?>) {
                for (Object key : ((Map<?, ?>) suspendMap).keySet()) {
                    String suspender = extractSuspendingPackageName(key);
                    if (suspender != null && !suspender.isEmpty() && !result.contains(suspender)) {
                        result.add(suspender);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return result;
    }

    private static String extractSuspendingPackageName(Object key) {
        if (key == null) {
            return null;
        }
        if (key instanceof String) {
            return (String) key;
        }
        try {
            java.lang.reflect.Field f = key.getClass().getField("packageName");
            Object val = f.get(key);
            if (val instanceof String) {
                return (String) val;
            }
        } catch (Throwable ignored) {
        }
        try {
            java.lang.reflect.Field f = key.getClass().getDeclaredField("packageName");
            f.setAccessible(true);
            Object val = f.get(key);
            if (val instanceof String) {
                return (String) val;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static Object getPackageManagerInternal(ClassLoader classLoader) {
        try {
            Class<?> localServicesClass = Class.forName("com.android.server.LocalServices", false, classLoader);
            Class<?> pmiClass = Class.forName("android.content.pm.PackageManagerInternal", false, classLoader);
            Method getService = localServicesClass.getMethod("getService", Class.class);
            return getService.invoke(null, pmiClass);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Object getPackageManagerServiceFromInternal(ClassLoader classLoader) {
        Object pmi = getPackageManagerInternal(classLoader);
        if (pmi != null) {
            for (String fieldName : new String[]{"this$0", "mService", "mPm"}) {
                try {
                    java.lang.reflect.Field f = pmi.getClass().getDeclaredField(fieldName);
                    f.setAccessible(true);
                    Object owner = f.get(pmi);
                    if (owner != null) {
                        return owner;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        Object iPm = getIPackageManager();
        if (iPm != null) {
            if (iPm.getClass().getName().endsWith("PackageManagerService")) {
                return iPm;
            }
            for (String fieldName : new String[]{"this$0", "mService", "mPm"}) {
                try {
                    java.lang.reflect.Field f = iPm.getClass().getDeclaredField(fieldName);
                    f.setAccessible(true);
                    Object owner = f.get(iPm);
                    if (owner != null) {
                        return owner;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return null;
    }

    private static boolean invokeSuspendPackageHelper(
            ClassLoader classLoader,
            String pkg,
            boolean suspended,
            String suspendingPackage,
            int userId,
            LogSink logger
    ) {
        if (classLoader == null) {
            return false;
        }
        try {
            Object pms = getPackageManagerServiceFromInternal(classLoader);
            if (pms == null) {
                return false;
            }
            java.lang.reflect.Field helperField = null;
            Class<?> current = pms.getClass();
            while (current != null && helperField == null) {
                try {
                    helperField = current.getDeclaredField("mSuspendPackageHelper");
                    helperField.setAccessible(true);
                } catch (NoSuchFieldException ignored) {
                    current = current.getSuperclass();
                }
            }
            if (helperField == null) {
                return false;
            }
            Object helper = helperField.get(pms);
            Method snapshotMethod = findMethod(pms.getClass(), "snapshotComputer");
            if (helper == null || snapshotMethod == null) {
                return false;
            }
            Object computer = snapshotMethod.invoke(pms);
            if (computer == null) {
                return false;
            }
            for (Method m : helper.getClass().getDeclaredMethods()) {
                if (!"setPackagesSuspended".equals(m.getName())) {
                    continue;
                }
                Class<?>[] pts = m.getParameterTypes();
                m.setAccessible(true);
                Object res = null;
                if (pts.length == 11 && pts[1] == String[].class && pts[2] == boolean.class && pts[6] == int.class && pts[7] == String.class && pts[10] == boolean.class) {
                    res = m.invoke(helper, computer, new String[]{pkg}, suspended, null, null, null, 0, suspendingPackage, userId, userId, false);
                } else if (pts.length == 10 && pts[1] == String[].class && pts[2] == boolean.class && pts[6] == int.class && pts[7] == String.class) {
                    res = m.invoke(helper, computer, new String[]{pkg}, suspended, null, null, null, 0, suspendingPackage, userId, userId);
                } else if (pts.length == 8 && pts[1] == String[].class && pts[2] == boolean.class && pts[6] == String.class && pts[7] == int.class) {
                    res = m.invoke(helper, computer, new String[]{pkg}, suspended, null, null, null, suspendingPackage, userId);
                } else {
                    continue;
                }
                return res instanceof String[] && ((String[]) res).length == 0;
            }
        } catch (Throwable e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            log(logger, "[system-freeze] SuspendPackageHelper(" + suspended + ", caller=" + suspendingPackage + "): " + cause.getMessage());
        }
        return false;
    }

    private static boolean isPackageFlagSuspended(Context context, String pkg, int userId) {
        ApplicationInfo info = getApplicationInfoAsUser(context, pkg, FreezeStateHelper.QUERY_ALL_FLAGS, userId);
        return info != null && (info.flags & ApplicationInfo.FLAG_SUSPENDED) != 0;
    }

    @SuppressLint("PrivateApi")
    private static boolean invokeSetPackagesSuspended(
            Object iPm,
            String pkg,
            boolean suspended,
            String suspendingPackage,
            int userId,
            LogSink logger
    ) {
        try {
            Class<?> dialogInfoClass = Class.forName("android.content.pm.SuspendDialogInfo");
            if (Build.VERSION.SDK_INT >= 34) {
                Method m9 = findMethod(
                        iPm.getClass(),
                        "setPackagesSuspendedAsUser",
                        String[].class,
                        boolean.class,
                        PersistableBundle.class,
                        PersistableBundle.class,
                        dialogInfoClass,
                        int.class,
                        String.class,
                        int.class,
                        int.class
                );
                if (m9 != null) {
                    Object res = m9.invoke(iPm, new String[]{pkg}, suspended, null, null, null, 0, suspendingPackage, userId, userId);
                    return res instanceof String[] && ((String[]) res).length == 0;
                }
            }
            Method m7 = findMethod(
                    iPm.getClass(),
                    "setPackagesSuspendedAsUser",
                    String[].class,
                    boolean.class,
                    PersistableBundle.class,
                    PersistableBundle.class,
                    dialogInfoClass,
                    String.class,
                    int.class
            );
            if (m7 != null) {
                Object res = m7.invoke(iPm, new String[]{pkg}, suspended, null, null, null, suspendingPackage, userId);
                return res instanceof String[] && ((String[]) res).length == 0;
            }
        } catch (Throwable e) {
            // Different suspending callers that don't own the suspension or lack UID match may throw/fail; ignore silently unless debugging.
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            log(logger, "[system-freeze] setPackagesSuspendedAsUser(" + suspended + ", caller=" + suspendingPackage + "): " + cause.getMessage());
        }
        return false;
    }

    @SuppressLint("PrivateApi")
    private static Object getIAppOpsService() {
        Object cached = cachedIAppOpsService;
        if (cached != null) {
            return cached;
        }
        try {
            Class<?> smClass = Class.forName("android.os.ServiceManager");
            IBinder binder = (IBinder) smClass.getMethod("getService", String.class).invoke(null, Context.APP_OPS_SERVICE);
            if (binder != null) {
                Class<?> stubClass = Class.forName("com.android.internal.app.IAppOpsService$Stub");
                Object svc = stubClass.getMethod("asInterface", IBinder.class).invoke(null, binder);
                cachedIAppOpsService = svc;
                return svc;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static int getRunAnyInBackgroundOp() {
        Integer cached = cachedRunAnyInBgOp;
        if (cached != null) {
            return cached;
        }
        int op = 70; // AppOpsManager.OP_RUN_ANY_IN_BACKGROUND
        try {
            Method m = AppOpsManager.class.getMethod("strOpToOp", String.class);
            Object res = m.invoke(null, "android:run_any_in_background");
            if (res instanceof Integer) {
                op = (Integer) res;
            }
        } catch (Throwable ignored) {
        }
        cachedRunAnyInBgOp = op;
        return op;
    }

    private static int readRunAnyInBackgroundMode(int uid, String pkg) {
        Object svc = getIAppOpsService();
        if (svc == null) {
            return -1;
        }
        try {
            Method m = findMethod(svc.getClass(), "checkOperation", int.class, int.class, String.class);
            if (m != null) {
                Object res = m.invoke(svc, getRunAnyInBackgroundOp(), uid, pkg);
                if (res instanceof Integer) {
                    return (Integer) res;
                }
            }
        } catch (Throwable ignored) {
        }
        return -1;
    }

    private static boolean setRunAnyInBackgroundMode(int uid, String pkg, int mode, LogSink logger) {
        Object svc = getIAppOpsService();
        if (svc == null) {
            return false;
        }
        try {
            Method m = findMethod(svc.getClass(), "setMode", int.class, int.class, String.class, int.class);
            if (m != null) {
                m.invoke(svc, getRunAnyInBackgroundOp(), uid, pkg, mode);
                return true;
            }
        } catch (Throwable e) {
            log(logger, "[system-freeze] setRunAnyInBackgroundMode error: " + e.getMessage());
        }
        return false;
    }

    private static Method findMethod(Class<?> clazz, String name, Class<?>... parameterTypes) {
        try {
            Method m = clazz.getMethod(name, parameterTypes);
            m.setAccessible(true);
            return m;
        } catch (NoSuchMethodException ignored) {
        }
        Class<?> current = clazz;
        while (current != null) {
            try {
                Method m = current.getDeclaredMethod(name, parameterTypes);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) {
                current = current.getSuperclass();
            }
        }
        return null;
    }

    private static void log(LogSink logger, String message) {
        if (logger != null) {
            logger.log(message);
        }
    }
}
