package com.kooritea.fcmfix.util;

import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Build;

import org.lsposed.hiddenapibypass.HiddenApiBypass;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;

/**
 * Shared detection helper for Disabled, Hidden, Suspended, and FCM-capable packages.
 */
public final class FreezeStateHelper {
    public static final int PRIVATE_FLAG_HIDDEN = 1;
    public static final int QUERY_ALL_FLAGS = PackageManager.MATCH_UNINSTALLED_PACKAGES | PackageManager.MATCH_DISABLED_COMPONENTS;
    public static final int QUERY_ALL_WITH_RECEIVERS_FLAGS = QUERY_ALL_FLAGS | PackageManager.GET_RECEIVERS;

    private static final String FCM_RECEIVER = "com.google.firebase.iid.FirebaseInstanceIdReceiver";
    private static final String GMS_MEASUREMENT_RECEIVER = "com.google.android.gms.measurement.AppMeasurementReceiver";
    private static volatile Field cachedPrivateFlagsField;
    private static volatile boolean privateFlagsLookupTried = false;

    private FreezeStateHelper() {
    }

    public static final class AppFreezeState {
        public final boolean installedForUser;
        public final boolean disabled;
        public final int enabledSetting;
        public final boolean hidden;
        public final boolean suspended;

        public AppFreezeState(boolean installedForUser, boolean disabled, int enabledSetting, boolean hidden, boolean suspended) {
            this.installedForUser = installedForUser;
            this.disabled = disabled;
            this.enabledSetting = enabledSetting;
            this.hidden = hidden;
            this.suspended = suspended;
        }

        public boolean isFrozen() {
            return disabled || hidden || suspended;
        }

        public String formatStateLabel() {
            if (!isFrozen()) {
                return "当前未冻结";
            }
            List<String> parts = new ArrayList<>(3);
            if (disabled) {
                parts.add("已停用");
            }
            if (hidden) {
                parts.add("已隐藏");
            }
            if (suspended) {
                parts.add("已暂停");
            }
            return String.join("+", parts);
        }
    }

    /**
     * Pure computation entry point (unit-testable without Android Context/PackageManager).
     */
    public static AppFreezeState computeFreezeState(
            boolean flagInstalled,
            boolean enabled,
            int enabledSetting,
            boolean hiddenFlag,
            boolean suspendedFlag
    ) {
        boolean installedForUser = flagInstalled || hiddenFlag;
        if (!installedForUser) {
            return new AppFreezeState(false, false, enabledSetting, false, false);
        }
        boolean isDisabled = !enabled
                || enabledSetting == PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                || enabledSetting == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER
                || enabledSetting == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED;
        return new AppFreezeState(true, isDisabled, enabledSetting, hiddenFlag, suspendedFlag);
    }

    public static AppFreezeState inspectApplicationInfo(PackageManager pm, ApplicationInfo appInfo) {
        if (appInfo == null) {
            return new AppFreezeState(false, false, PackageManager.COMPONENT_ENABLED_STATE_DEFAULT, false, false);
        }
        boolean flagInstalled = (appInfo.flags & ApplicationInfo.FLAG_INSTALLED) != 0;
        boolean hidden = isApplicationHidden(pm, appInfo, flagInstalled);
        boolean suspended = (appInfo.flags & ApplicationInfo.FLAG_SUSPENDED) != 0;
        int enabledSetting = PackageManager.COMPONENT_ENABLED_STATE_DEFAULT;
        try {
            enabledSetting = pm.getApplicationEnabledSetting(appInfo.packageName);
        } catch (Throwable ignored) {
        }
        return computeFreezeState(flagInstalled, appInfo.enabled, enabledSetting, hidden, suspended);
    }

    public static boolean isApplicationHidden(PackageManager pm, ApplicationInfo appInfo, boolean flagInstalled) {
        Integer privateFlags = readPrivateFlags(appInfo);
        if (privateFlags != null) {
            return (privateFlags & PRIVATE_FLAG_HIDDEN) != 0;
        }
        // Fallback via public API: hidden packages stay FLAG_INSTALLED but fail standard getApplicationInfo(pkg, 0).
        if (flagInstalled && pm != null) {
            try {
                pm.getApplicationInfo(appInfo.packageName, 0);
                return false;
            } catch (PackageManager.NameNotFoundException e) {
                return true;
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    private static Integer readPrivateFlags(ApplicationInfo appInfo) {
        Field field = cachedPrivateFlagsField;
        if (field == null && !privateFlagsLookupTried) {
            privateFlagsLookupTried = true;
            try {
                Field publicLookup = ApplicationInfo.class.getField("privateFlags");
                publicLookup.setAccessible(true);
                field = publicLookup;
            } catch (Throwable ignored) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    try {
                        for (Field f : HiddenApiBypass.getInstanceFields(ApplicationInfo.class)) {
                            if ("privateFlags".equals(f.getName())) {
                                f.setAccessible(true);
                                field = f;
                                break;
                            }
                        }
                    } catch (Throwable ignored2) {
                    }
                }
            }
            cachedPrivateFlagsField = field;
        }
        if (field != null) {
            try {
                return field.getInt(appInfo);
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    public static boolean hasFcmReceiver(PackageInfo packageInfo) {
        if (packageInfo == null || packageInfo.receivers == null) {
            return false;
        }
        for (ActivityInfo receiverInfo : packageInfo.receivers) {
            if (receiverInfo != null && (FCM_RECEIVER.equals(receiverInfo.name) || GMS_MEASUREMENT_RECEIVER.equals(receiverInfo.name))) {
                return true;
            }
        }
        return false;
    }
}
