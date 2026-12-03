package dev.ferrofoundry.ferrostore.data

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import dev.ferrofoundry.ferrostore.model.InstalledAppInfo

class InstalledAppsTracker(private val context: Context) {

    fun scanInstalledApps(includeSystem: Boolean = false): Map<String, InstalledAppInfo> {
        val pm = context.packageManager
        val packages = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getInstalledPackages(PackageManager.PackageInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            pm.getInstalledPackages(0)
        }

        val map = LinkedHashMap<String, InstalledAppInfo>(packages.size)
        for (pkg in packages) {
            val appInfo = pkg.applicationInfo ?: continue
            val isSystem = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            if (!includeSystem && isSystem) continue

            val leanbackIntent = pm.getLeanbackLaunchIntentForPackage(pkg.packageName)
            val label = runCatching { pm.getApplicationLabel(appInfo).toString() }
                .getOrDefault(pkg.packageName)

            map[pkg.packageName] = InstalledAppInfo(
                packageName = pkg.packageName,
                label = label,
                versionName = pkg.versionName ?: "?",
                versionCode = pkg.longVersionCode,
                isSystemApp = isSystem,
                isTvNative = leanbackIntent != null
            )
        }
        return map
    }

    fun launchApp(packageName: String): Boolean {
        val pm = context.packageManager
        val intent = pm.getLeanbackLaunchIntentForPackage(packageName)
            ?: pm.getLaunchIntentForPackage(packageName)
            ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        return true
    }
}
