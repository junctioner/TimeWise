package com.junctioner.timewise

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SystemUiPackagePolicyTest {
    private val policy = SystemUiPackagePolicy()

    @Test
    fun knownSystemUiPackagesAreExcluded() {
        val observedOnTargetDevice = listOf(
            "android",
            "com.huawei.android.launcher",
            "com.android.settings",
            "com.android.permissioncontroller",
            "com.android.systemui"
        )
        observedOnTargetDevice.forEach { assertTrue(it, policy.isSystemUi(it)) }
    }

    @Test
    fun thirdPartyPackagesStayEligible() {
        val ordinary = listOf(
            "com.quark.browser",
            "com.baidu.searchbox",
            "com.junctioner.timewise",
            "com.android.chrome"
        )
        ordinary.forEach { assertFalse(it, policy.isSystemUi(it)) }
    }

    @Test
    fun blankPackageIsNotSystemUiButNeverEligible() {
        assertFalse(policy.isSystemUi(null))
        assertFalse(policy.isSystemUi(""))
        assertNull(policy.effectiveForeground(ForegroundState(null, "UNKNOWN", 100)))
    }

    @Test
    fun effectiveForegroundPausesOnSystemUiAndKeepsThirdPartyState() {
        val launcher = ForegroundState("com.huawei.android.launcher", "ACTIVITY_RESUMED", 100)
        val permissionDialog = ForegroundState("com.android.permissioncontroller", "ACTIVITY_RESUMED", 200)
        val ordinary = ForegroundState("com.quark.browser", "ACTIVITY_RESUMED", 300)

        assertNull(policy.effectiveForeground(launcher))
        assertNull(policy.effectiveForeground(permissionDialog))
        assertEquals(ordinary, policy.effectiveForeground(ordinary))
    }

    @Test
    fun extraSystemUiPackagesCanBeAddedForOemInterfaces() {
        val extended = SystemUiPackagePolicy(setOf("com.example.oem.panel"))
        val state = ForegroundState("com.example.oem.panel", "ACTIVITY_RESUMED", 100)

        assertTrue(extended.isSystemUi("com.example.oem.panel"))
        assertNull(extended.effectiveForeground(state))
        assertFalse(policy.isSystemUi("com.example.oem.panel"))
    }
}
