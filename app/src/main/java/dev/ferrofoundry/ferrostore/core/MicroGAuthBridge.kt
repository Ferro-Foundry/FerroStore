package dev.ferrofoundry.ferrostore.core

import android.accounts.AccountManager
import android.app.Activity
import android.content.Context
import android.net.Uri
import android.os.Build

data class MicroGStatus(
    val microGInstalled: Boolean,
    val auroraInstalled: Boolean,
    val gsfIdHex: String,
    val googleAccounts: List<String>
)

/**
 * Bridges on-device microG Services Core (`com.google.android.gms`) and GSF provider
 * so Play Store FDFE can authenticate with either a signed-in microG Google account
 * or an anonymous Aurora dispenser session.
 */
class MicroGAuthBridge(private val context: Context) {

    fun inspect(): MicroGStatus {
        val pm = context.packageManager
        val microGInstalled = isPackagePresent(pm, "com.google.android.gms")
        val auroraInstalled = isPackagePresent(pm, "com.aurora.store")
        val gsfIdHex = readGsfIdHex()
        val accounts = runCatching {
            AccountManager.get(context)
                .getAccountsByType("com.google")
                .map { it.name }
        }.getOrDefault(emptyList())

        return MicroGStatus(
            microGInstalled = microGInstalled,
            auroraInstalled = auroraInstalled,
            gsfIdHex = gsfIdHex,
            googleAccounts = accounts
        )
    }

    fun readGsfIdHex(): String {
        return runCatching {
            val uri = Uri.parse("content://com.google.android.gsf.gservices")
            context.contentResolver.query(uri, null, null, arrayOf("android_id"), null)?.use { c ->
                if (c.moveToFirst() && c.columnCount >= 2) {
                    val decimalStr = c.getString(1) ?: return@use ""
                    val idLong = decimalStr.toLongOrNull() ?: return@use decimalStr
                    java.lang.Long.toHexString(idLong)
                } else {
                    ""
                }
            } ?: ""
        }.getOrDefault("")
    }

    /**
     * Blocking call (invoke off main thread) to acquire a Play OAuth token from microG's
     * AccountManager for the first signed-in Google account on the STB.
     */
    fun fetchMicroGPlayToken(activity: Activity): Result<Pair<String, String>> {
        return runCatching {
            val am = AccountManager.get(context)
            val accounts = am.getAccountsByType("com.google")
            val account = accounts.firstOrNull()
                ?: error("No Google account signed into microG on this STB")

            val scopes = listOf(
                "oauth2:https://www.googleapis.com/auth/googleplay",
                "androidmarket"
            )
            var lastErr: Throwable? = null
            for (scope in scopes) {
                try {
                    val bundle = am.getAuthToken(account, scope, null, activity, null, null).result
                    val token = bundle?.getString(AccountManager.KEY_AUTHTOKEN).orEmpty()
                    if (token.isNotBlank()) {
                        return@runCatching (account.name to token)
                    }
                } catch (t: Throwable) {
                    lastErr = t
                }
            }
            throw (lastErr ?: IllegalStateException("microG returned an empty Play token"))
        }
    }

    private fun isPackagePresent(pm: android.content.pm.PackageManager, pkg: String): Boolean {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(pkg, android.content.pm.PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(pkg, 0)
            }
            true
        }.getOrDefault(false)
    }
}
