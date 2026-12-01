package com.miko.glasslayer.transsion.data.source

object ReportContract {
    const val APP_PACKAGE = "com.miko.glasslayer.transsion"
    const val SYSTEMUI_PACKAGE = "com.android.systemui"
    val APP_SCOPES = listOf("com.android.settings", "com.google.android.packageinstaller", "com.android.packageinstaller", "com.google.android.inputmethod.latin")
    const val ACTION_REPORT = "com.miko.glasslayer.transsion.action.HOOK_REPORT"
    const val ACTION_REQUEST = "com.miko.glasslayer.transsion.action.REQUEST_HOOK_REPORT"
    const val EXTRA_REPORT = "report"
}
