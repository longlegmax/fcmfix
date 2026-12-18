package com.kooritea.fcmfix.util;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertTrue;

public class FcmFixConfigTest {

    @Test
    public void clampRefreezeDelaySeconds_enforcesBounds() {
        assertEquals(FcmFixConfig.MIN_REFREEZE_DELAY_SECONDS, FcmFixConfig.clampRefreezeDelaySeconds(0));
        assertEquals(FcmFixConfig.MIN_REFREEZE_DELAY_SECONDS, FcmFixConfig.clampRefreezeDelaySeconds(-50));
        assertEquals(1, FcmFixConfig.clampRefreezeDelaySeconds(1));
        assertEquals(20, FcmFixConfig.clampRefreezeDelaySeconds(20));
        assertEquals(300, FcmFixConfig.clampRefreezeDelaySeconds(300));
        assertEquals(FcmFixConfig.MAX_REFREEZE_DELAY_SECONDS, FcmFixConfig.clampRefreezeDelaySeconds(301));
        assertEquals(FcmFixConfig.MAX_REFREEZE_DELAY_SECONDS, FcmFixConfig.clampRefreezeDelaySeconds(Integer.MAX_VALUE));
    }

    @Test
    public void snapshot_defaultsAndDefensiveCopy() {
        FcmFixConfig.Snapshot original = new FcmFixConfig.Snapshot();
        assertTrue(original.enableSystemFrozenApp);
        assertEquals(20, original.systemRefreezeDelaySeconds);
        assertFalse(original.includeIceBoxDisableApp);
        assertTrue(original.allowList.isEmpty());
        assertTrue(original.systemUnfreezeAllowList.isEmpty());

        original.allowList.add("com.example.a");
        original.systemUnfreezeAllowList.add("com.example.b");
        original.systemRefreezeDelaySeconds = 999;

        FcmFixConfig.Snapshot copy = new FcmFixConfig.Snapshot(original);
        assertNotSame(original.allowList, copy.allowList);
        assertNotSame(original.systemUnfreezeAllowList, copy.systemUnfreezeAllowList);
        assertEquals(FcmFixConfig.MAX_REFREEZE_DELAY_SECONDS, copy.systemRefreezeDelaySeconds);

        copy.systemUnfreezeAllowList.add("com.example.c");
        assertFalse(original.systemUnfreezeAllowList.contains("com.example.c"));
    }
}
