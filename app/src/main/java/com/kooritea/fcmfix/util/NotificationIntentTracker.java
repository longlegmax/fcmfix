package com.kooritea.fcmfix.util;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.WeakHashMap;

/**
 * Thread-safe weak tracker distinguishing clickable notification PendingIntent tokens
 * from notification delete intents, plus target package extraction helpers.
 */
public final class NotificationIntentTracker {
    private final Object lock = new Object();
    private final WeakHashMap<Object, String> clickTokens = new WeakHashMap<>();
    private final WeakHashMap<Object, Boolean> deleteTokens = new WeakHashMap<>();

    /**
     * Records click and delete PendingIntent binder tokens extracted from a posted notification.
     * Delete tokens always take precedence so swipe-to-dismiss never triggers unfreeze.
     */
    public void recordNotification(
            String ownerPackage,
            Collection<?> clickIntentTokens,
            Collection<?> deleteIntentTokens
    ) {
        synchronized (lock) {
            if (clickIntentTokens != null) {
                for (Object token : clickIntentTokens) {
                    if (token == null || deleteTokens.containsKey(token)) {
                        continue;
                    }
                    clickTokens.put(token, ownerPackage == null ? "" : ownerPackage);
                }
            }
            if (deleteIntentTokens != null) {
                for (Object token : deleteIntentTokens) {
                    if (token == null) {
                        continue;
                    }
                    clickTokens.remove(token);
                    deleteTokens.put(token, Boolean.TRUE);
                }
            }
        }
    }

    /**
     * Returns true if executing the given PendingIntent token represents a notification click
     * rather than a notification dismissal or unrelated background PendingIntent.
     */
    public boolean shouldHandleSend(Object token, boolean isSystemUiCaller) {
        if (token == null) {
            return false;
        }
        synchronized (lock) {
            if (deleteTokens.containsKey(token)) {
                return false;
            }
            if (clickTokens.containsKey(token)) {
                return true;
            }
        }
        return isSystemUiCaller;
    }

    /**
     * Resolves candidate target packages for a PendingIntent send. Explicit intent targets
     * take precedence so action buttons pointing to another package (e.g. system settings)
     * do not inadvertently unfreeze the notification sender.
     */
    public static List<String> collectTargetPackages(
            String keyPackageName,
            String requestComponentPackage,
            String requestIntentPackage,
            String fillInComponentPackage,
            String fillInIntentPackage
    ) {
        List<String> explicit = new ArrayList<>(4);
        addUniqueNonEmpty(explicit, requestComponentPackage);
        addUniqueNonEmpty(explicit, requestIntentPackage);
        addUniqueNonEmpty(explicit, fillInComponentPackage);
        addUniqueNonEmpty(explicit, fillInIntentPackage);
        if (!explicit.isEmpty()) {
            return Collections.unmodifiableList(explicit);
        }
        if (keyPackageName != null && !keyPackageName.isEmpty()) {
            return Collections.singletonList(keyPackageName);
        }
        return Collections.emptyList();
    }

    private static void addUniqueNonEmpty(List<String> list, String value) {
        if (value != null && !value.isEmpty() && !list.contains(value)) {
            list.add(value);
        }
    }
}
