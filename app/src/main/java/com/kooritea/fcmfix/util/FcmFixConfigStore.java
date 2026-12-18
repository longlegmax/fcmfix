package com.kooritea.fcmfix.util;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.atomic.AtomicBoolean;

import io.github.libxposed.service.XposedService;
import io.github.libxposed.service.XposedServiceHelper;

/**
 * UI-process config store managing libxposed RemotePreferences connection and updates.
 */
public final class FcmFixConfigStore {
    private static final String TAG = "FcmFixConfigStore";

    public interface Listener {
        void onConfigServiceStateChanged(boolean connected);
    }

    public interface Mutator {
        void mutate(FcmFixConfig.Snapshot snapshot);
    }

    private static final AtomicBoolean serviceInitStarted = new AtomicBoolean(false);
    private static final Set<Listener> listeners = new CopyOnWriteArraySet<>();
    private static final Handler mainHandler = new Handler(Looper.getMainLooper());
    private static volatile XposedService xposedService;

    private FcmFixConfigStore() {
    }

    public static void ensureServiceInitialized() {
        if (!serviceInitStarted.compareAndSet(false, true)) {
            return;
        }
        try {
            XposedServiceHelper.registerListener(new XposedServiceHelper.OnServiceListener() {
                @Override
                public void onServiceBind(@NonNull XposedService service) {
                    xposedService = service;
                    notifyListeners(true);
                }

                @Override
                public void onServiceDied(@NonNull XposedService service) {
                    if (xposedService == service) {
                        xposedService = null;
                        notifyListeners(false);
                    }
                }
            });
        } catch (Throwable e) {
            serviceInitStarted.set(false);
            Log.e(TAG, "initXposedService failed", e);
        }
    }

    public static void addListener(@NonNull Listener listener) {
        listeners.add(listener);
        ensureServiceInitialized();
        if (xposedService != null) {
            mainHandler.post(() -> listener.onConfigServiceStateChanged(true));
        }
    }

    public static void removeListener(@NonNull Listener listener) {
        listeners.remove(listener);
    }

    private static void notifyListeners(boolean connected) {
        mainHandler.post(() -> {
            for (Listener listener : listeners) {
                listener.onConfigServiceStateChanged(connected);
            }
        });
    }

    public static boolean isServiceConnected() {
        return getRemotePreferencesOrNull() != null;
    }

    @Nullable
    private static SharedPreferences getRemotePreferencesOrNull() {
        XposedService service = xposedService;
        if (service == null) {
            return null;
        }
        try {
            return service.getRemotePreferences(FcmFixConfig.PREF_NAME);
        } catch (Throwable e) {
            Log.e(TAG, "getRemotePreferences failed", e);
            return null;
        }
    }

    @NonNull
    public static synchronized FcmFixConfig.Snapshot readSnapshot() {
        FcmFixConfig.Snapshot snapshot = new FcmFixConfig.Snapshot();
        SharedPreferences pref = getRemotePreferencesOrNull();
        if (pref == null) {
            return snapshot;
        }
        Set<String> savedAllow = pref.getStringSet(FcmFixConfig.KEY_ALLOW_LIST, null);
        if (savedAllow != null) {
            snapshot.allowList.addAll(savedAllow);
        }
        snapshot.disableAutoCleanNotification = pref.getBoolean(FcmFixConfig.KEY_DISABLE_AUTO_CLEAN_NOTIFICATION, false);
        snapshot.includeIceBoxDisableApp = pref.getBoolean(FcmFixConfig.KEY_INCLUDE_ICEBOX_DISABLE_APP, false);
        snapshot.noResponseNotification = pref.getBoolean(FcmFixConfig.KEY_NO_RESPONSE_NOTIFICATION, false);
        snapshot.enableSystemFrozenApp = pref.getBoolean(
                FcmFixConfig.KEY_ENABLE_SYSTEM_FROZEN_APP,
                FcmFixConfig.DEFAULT_ENABLE_SYSTEM_FROZEN_APP
        );
        Set<String> savedSystemUnfreeze = pref.getStringSet(FcmFixConfig.KEY_SYSTEM_UNFREEZE_ALLOW_LIST, null);
        if (savedSystemUnfreeze != null) {
            snapshot.systemUnfreezeAllowList.addAll(savedSystemUnfreeze);
        }
        snapshot.systemRefreezeDelaySeconds = FcmFixConfig.clampRefreezeDelaySeconds(
                pref.getInt(FcmFixConfig.KEY_SYSTEM_REFREEZE_DELAY_SECONDS, FcmFixConfig.DEFAULT_REFREEZE_DELAY_SECONDS)
        );
        return snapshot;
    }

    @NonNull
    public static synchronized FcmFixConfig.Snapshot update(@NonNull Context context, @NonNull Mutator mutator) {
        SharedPreferences pref = getRemotePreferencesOrNull();
        if (pref == null) {
            throw new IllegalStateException("XposedService 未连接，无法写入远程配置");
        }
        FcmFixConfig.Snapshot snapshot = readSnapshot();
        mutator.mutate(snapshot);
        snapshot.systemRefreezeDelaySeconds = FcmFixConfig.clampRefreezeDelaySeconds(snapshot.systemRefreezeDelaySeconds);

        boolean saved = pref.edit()
                .putBoolean(FcmFixConfig.KEY_INIT, true)
                .putStringSet(FcmFixConfig.KEY_ALLOW_LIST, new HashSet<>(snapshot.allowList))
                .putBoolean(FcmFixConfig.KEY_DISABLE_AUTO_CLEAN_NOTIFICATION, snapshot.disableAutoCleanNotification)
                .putBoolean(FcmFixConfig.KEY_INCLUDE_ICEBOX_DISABLE_APP, snapshot.includeIceBoxDisableApp)
                .putBoolean(FcmFixConfig.KEY_NO_RESPONSE_NOTIFICATION, snapshot.noResponseNotification)
                .putBoolean(FcmFixConfig.KEY_ENABLE_SYSTEM_FROZEN_APP, snapshot.enableSystemFrozenApp)
                .putStringSet(FcmFixConfig.KEY_SYSTEM_UNFREEZE_ALLOW_LIST, new HashSet<>(snapshot.systemUnfreezeAllowList))
                .putInt(FcmFixConfig.KEY_SYSTEM_REFREEZE_DELAY_SECONDS, snapshot.systemRefreezeDelaySeconds)
                .commit();
        if (!saved) {
            throw new IllegalStateException("配置写入失败");
        }
        context.sendBroadcast(new Intent(FcmFixConfig.ACTION_UPDATE_CONFIG));
        return snapshot;
    }
}
