package com.kooritea.fcmfix.util;

import java.util.HashSet;
import java.util.Set;

/**
 * Pure configuration keys, defaults, clamping helpers, and immutable-friendly config snapshot.
 * Safe to reference from both system_server Xposed hooks and JVM unit tests.
 */
public final class FcmFixConfig {
    public static final String PREF_NAME = "config";
    public static final String ACTION_UPDATE_CONFIG = "com.kooritea.fcmfix.update.config";

    public static final String KEY_INIT = "init";
    public static final String KEY_ALLOW_LIST = "allowList";
    public static final String KEY_DISABLE_AUTO_CLEAN_NOTIFICATION = "disableAutoCleanNotification";
    public static final String KEY_INCLUDE_ICEBOX_DISABLE_APP = "includeIceBoxDisableApp";
    public static final String KEY_NO_RESPONSE_NOTIFICATION = "noResponseNotification";
    public static final String KEY_ENABLE_SYSTEM_FROZEN_APP = "enableSystemFrozenApp";
    public static final String KEY_SYSTEM_UNFREEZE_ALLOW_LIST = "systemUnfreezeAllowList";
    public static final String KEY_SYSTEM_REFREEZE_DELAY_SECONDS = "systemRefreezeDelaySeconds";

    public static final boolean DEFAULT_ENABLE_SYSTEM_FROZEN_APP = true;
    public static final int DEFAULT_REFREEZE_DELAY_SECONDS = 20;
    public static final int MIN_REFREEZE_DELAY_SECONDS = 1;
    public static final int MAX_REFREEZE_DELAY_SECONDS = 300;

    public static final class Snapshot {
        public final Set<String> allowList;
        public boolean disableAutoCleanNotification;
        public boolean includeIceBoxDisableApp;
        public boolean noResponseNotification;
        public boolean enableSystemFrozenApp;
        public final Set<String> systemUnfreezeAllowList;
        public int systemRefreezeDelaySeconds;

        public Snapshot() {
            this.allowList = new HashSet<>();
            this.disableAutoCleanNotification = false;
            this.includeIceBoxDisableApp = false;
            this.noResponseNotification = false;
            this.enableSystemFrozenApp = DEFAULT_ENABLE_SYSTEM_FROZEN_APP;
            this.systemUnfreezeAllowList = new HashSet<>();
            this.systemRefreezeDelaySeconds = DEFAULT_REFREEZE_DELAY_SECONDS;
        }

        public Snapshot(Snapshot other) {
            this.allowList = new HashSet<>(other.allowList);
            this.disableAutoCleanNotification = other.disableAutoCleanNotification;
            this.includeIceBoxDisableApp = other.includeIceBoxDisableApp;
            this.noResponseNotification = other.noResponseNotification;
            this.enableSystemFrozenApp = other.enableSystemFrozenApp;
            this.systemUnfreezeAllowList = new HashSet<>(other.systemUnfreezeAllowList);
            this.systemRefreezeDelaySeconds = clampRefreezeDelaySeconds(other.systemRefreezeDelaySeconds);
        }
    }

    private FcmFixConfig() {
    }

    public static int clampRefreezeDelaySeconds(int seconds) {
        if (seconds < MIN_REFREEZE_DELAY_SECONDS) {
            return MIN_REFREEZE_DELAY_SECONDS;
        }
        if (seconds > MAX_REFREEZE_DELAY_SECONDS) {
            return MAX_REFREEZE_DELAY_SECONDS;
        }
        return seconds;
    }
}
