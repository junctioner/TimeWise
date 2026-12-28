package com.junctioner.timewise

/**
 * M2 timing eligibility policy for system UI packages (PRD 2.2).
 *
 * PRD 2.2 pauses timing when the user returns to the launcher or enters a
 * system interface. UsageEvents reports those interfaces as ordinary package
 * names, so the timing engine must not treat them as an eligible foreground
 * application. M1's diagnostic state machine and screen are intentionally left
 * unchanged: this policy is applied only when M2 decides whether a confirmed
 * foreground state may accumulate usage time.
 *
 * The default set contains exact, known system UI package names observed on
 * the target device or standard AOSP/OEM builds. Unknown packages are never
 * guessed to be system UI, to avoid excluding ordinary third-party apps;
 * OEM-specific system interfaces must be added explicitly through
 * [extraSystemUiPackages] after device verification.
 */
class SystemUiPackagePolicy(
    private val extraSystemUiPackages: Set<String> = emptySet()
) {
    fun isSystemUi(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        return packageName in DEFAULT_SYSTEM_UI_PACKAGES || packageName in extraSystemUiPackages
    }

    /**
     * Returns the state only when it represents an eligible foreground app;
     * null means timing must pause (system UI, UNKNOWN or empty package).
     */
    fun effectiveForeground(state: ForegroundState): ForegroundState? =
        if (state.packageName.isNullOrBlank() || isSystemUi(state.packageName)) null else state

    companion object {
        val DEFAULT_SYSTEM_UI_PACKAGES: Set<String> = setOf(
            "android",
            "com.android.systemui",
            "com.android.keyguard",
            "com.android.settings",
            "com.android.permissioncontroller",
            "com.android.packageinstaller",
            "com.android.launcher",
            "com.google.android.apps.nexuslauncher",
            "com.huawei.android.launcher",
            "com.miui.home",
            "com.samsung.android.launcher",
            "com.oppo.launcher",
            "com.vivo.launcher",
            "com.oneplus.launcher"
        )
    }
}
