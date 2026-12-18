package com.kooritea.fcmfix.util;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class NotificationIntentTrackerTest {

    @Test
    public void clickTokens_allowThirdPartyLaunchers_whileDeleteTokensBlockSystemUi() {
        NotificationIntentTracker tracker = new NotificationIntentTracker();
        Object contentToken = new Object();
        Object actionToken = new Object();
        Object deleteToken = new Object();
        Object unknownToken = new Object();

        tracker.recordNotification(
                "ch.protonmail.android",
                Arrays.asList(contentToken, actionToken),
                Collections.singletonList(deleteToken)
        );

        assertTrue(tracker.shouldHandleSend(contentToken, false));
        assertTrue(tracker.shouldHandleSend(actionToken, false));
        assertTrue(tracker.shouldHandleSend(contentToken, true));

        assertFalse(tracker.shouldHandleSend(deleteToken, true));
        assertFalse(tracker.shouldHandleSend(deleteToken, false));

        assertFalse(tracker.shouldHandleSend(unknownToken, false));
        assertTrue(tracker.shouldHandleSend(unknownToken, true));
        assertFalse(tracker.shouldHandleSend(null, true));
    }

    @Test
    public void deleteTokenPrecedence_overridesEarlierClickRegistration() {
        NotificationIntentTracker tracker = new NotificationIntentTracker();
        Object sharedToken = new Object();

        tracker.recordNotification(
                "com.example.chat",
                Collections.singletonList(sharedToken),
                Collections.emptyList()
        );
        assertTrue(tracker.shouldHandleSend(sharedToken, true));

        tracker.recordNotification(
                "com.example.chat",
                Collections.singletonList(sharedToken),
                Collections.singletonList(sharedToken)
        );
        assertFalse(tracker.shouldHandleSend(sharedToken, true));
        assertFalse(tracker.shouldHandleSend(sharedToken, false));
    }

    @Test
    public void collectTargetPackages_prioritizesExplicitTargetsAndDeduplicates() {
        List<String> sameExplicit = NotificationIntentTracker.collectTargetPackages(
                "ch.protonmail.android",
                "ch.protonmail.android",
                "ch.protonmail.android",
                null,
                null
        );
        assertEquals(Collections.singletonList("ch.protonmail.android"), sameExplicit);

        List<String> actionToSettings = NotificationIntentTracker.collectTargetPackages(
                "ch.protonmail.android",
                "com.android.settings",
                null,
                null,
                null
        );
        assertEquals(Collections.singletonList("com.android.settings"), actionToSettings);

        List<String> implicitBroadcast = NotificationIntentTracker.collectTargetPackages(
                "ch.protonmail.android",
                null,
                null,
                null,
                null
        );
        assertEquals(Collections.singletonList("ch.protonmail.android"), implicitBroadcast);

        List<String> fillInTarget = NotificationIntentTracker.collectTargetPackages(
                "android",
                null,
                null,
                "ch.protonmail.android",
                null
        );
        assertEquals(Collections.singletonList("ch.protonmail.android"), fillInTarget);
    }
}
