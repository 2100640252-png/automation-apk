package com.automation.work

import android.content.Context
import android.content.Intent

/**
 * 已安装软件识别：列出手机里可启动的软件（名字 + 包名）。
 * 依赖 QUERY_ALL_PACKAGES 权限和 manifest 里的 <queries> 声明，
 * 否则 Android 11+ 会过滤掉大部分软件，导致误报未安装。
 */
object InstalledApps {

    data class Info(
        val label: String,
        val packageName: String
    )

    fun listLaunchable(context: Context): List<Info> {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = runCatching {
            context.packageManager.queryIntentActivities(intent, 0)
        }.getOrDefault(emptyList())
        return resolved
            .map { info ->
                Info(
                    label = info.loadLabel(context.packageManager).toString().trim(),
                    packageName = info.activityInfo.packageName
                )
            }
            .filter { it.packageName != context.packageName && it.label.isNotBlank() }
            .distinctBy { it.packageName }
            .sortedBy { it.label }
    }

    fun isInstalled(context: Context, packageName: String): Boolean {
        if (packageName.isBlank()) return false
        return runCatching {
            context.packageManager.getPackageInfo(packageName, 0)
            true
        }.getOrDefault(false)
    }

    fun candidates(context: Context): List<AppCandidate> =
        listLaunchable(context).map { AppCandidate(it.label, it.packageName) }
}
