package com.kooritea.fcmfix.util;

import android.content.pm.PackageManager;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class FreezeStateHelperTest {

    @Test
    public void uninstalledNonHiddenPackage_isNotMarkedInstalledOrFrozen() {
        FreezeStateHelper.AppFreezeState state = FreezeStateHelper.computeFreezeState(
                false,
                true,
                PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
                false,
                false
        );
        assertFalse(state.installedForUser);
        assertFalse(state.isFrozen());
    }

    @Test
    public void normalInstalledPackage_isNotFrozen() {
        FreezeStateHelper.AppFreezeState state = FreezeStateHelper.computeFreezeState(
                true,
                true,
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                false,
                false
        );
        assertTrue(state.installedForUser);
        assertFalse(state.isFrozen());
        assertEquals("当前未冻结", state.formatStateLabel());
    }

    @Test
    public void disabledUserPackage_detectsDisabledAndPreservesSetting() {
        FreezeStateHelper.AppFreezeState state = FreezeStateHelper.computeFreezeState(
                true,
                false,
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER,
                false,
                false
        );
        assertTrue(state.installedForUser);
        assertTrue(state.disabled);
        assertFalse(state.hidden);
        assertFalse(state.suspended);
        assertTrue(state.isFrozen());
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER, state.enabledSetting);
        assertEquals("已停用", state.formatStateLabel());
    }

    @Test
    public void hiddenAndSuspendedPackage_formatsCompoundState() {
        FreezeStateHelper.AppFreezeState state = FreezeStateHelper.computeFreezeState(
                true,
                false,
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                true,
                true
        );
        assertTrue(state.installedForUser);
        assertTrue(state.disabled);
        assertTrue(state.hidden);
        assertTrue(state.suspended);
        assertEquals("已停用+已隐藏+已暂停", state.formatStateLabel());
    }
}
