package dev.ferrofoundry.ferrostore.core

import android.accounts.AccountManager
import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings

data class MicroGStatus(
    val microGInstalled: Boolean,
    val companionInstalled: Boolean,
    val gsfIdHex: String,
    val googleAccounts: List<String>
)

sealed interface MicroGTokenOutcome {
    data class Success(val email: String, val token: String) : MicroGTokenOutcome
    data class NeedsConsent(val intent: Intent) : MicroGTokenOutcome
    data class Failure(val reason: String) : MicroGTokenOutcome
}

class MicroGAuthBridge(private val context: Context) {

    fun inspect(): MicroGStatus {
        val pm = context.packageManager
        val microGInstalled = isPackagePresent(pm, "com.google.android.gms")
        val companionInstalled = isPackagePresent(pm, "com.android.vending")
        val gsfIdHex = readGsfIdHex()
        val accounts = runCatching {
            AccountManager.get(context)
                .getAccountsByType("com.google")
                .map { it.name }
        }.getOrDefault(emptyList())

        return MicroGStatus(
            microGInstalled = microGInstalled,
            companionInstalled = companionInstalled,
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

    fun openMicroGSettings(activity: Activity): Boolean {
        val candidates = listOf(
            Intent().setComponent(ComponentName("com.google.android.gms", "org.microg.gms.ui.SettingsActivity")),
            context.packageManager.getLaunchIntentForPackage("com.google.android.gms"),
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:com.google.android.gms"))
        )
        for (intent in candidates) {
            if (intent == null) continue
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val ok = runCatching {
                activity.startActivity(intent)
                true
            }.getOrDefault(false)
            if (ok) return true
        }
        return false
    }

    fun launchAddGoogleAccount(activity: Activity, onDone: (String) -> Unit) {
        val directLogin = Intent().setComponent(
            ComponentName("com.google.android.gms", "org.microg.gms.auth.login.LoginActivity")
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        val launchedDirect = runCatching {
            activity.startActivity(directLogin)
            true
        }.getOrDefault(false)

        if (launchedDirect) {
            onDone("Opened microG Google sign-in — sign in, then press 'Activate Google Account'")
            return
        }

        runCatching {
            AccountManager.get(context).addAccount(
                "com.google",
                null,
                null,
                null,
                activity,
                { future ->
                    val msg = runCatching {
                        future.result
                        "Google account added — press 'Activate Google Account'"
                    }.getOrElse { err ->
                        "Sign-in closed: ${err.message}"
                    }
                    onDone(msg)
                },
                null
            )
        }.onFailure { err ->
            onDone("Could not open Google login: ${err.message}")
        }
    }

    fun fetchMicroGPlayToken(activity: Activity): MicroGTokenOutcome {
        val am = AccountManager.get(context)
        val accounts = runCatching { am.getAccountsByType("com.google") }.getOrDefault(emptyArray())
        val account = accounts.firstOrNull()
            ?: return MicroGTokenOutcome.Failure("No Google account signed into microG yet — press 'Sign in Google (microG)' first")

        val scopes = listOf(
            "oauth2:https://www.googleapis.com/auth/googleplay",
            "oauth2:https://www.googleapis.com/auth/androidmarket",
            "androidmarket",
            "ac2dm"
        )
        var lastErr = "microG returned an empty Play token"
        for (scope in scopes) {
            try {
                val bundle = am.getAuthToken(account, scope, null, activity, null, null).result
                val token = bundle?.getString(AccountManager.KEY_AUTHTOKEN).orEmpty()
                if (token.isNotBlank()) {
                    return MicroGTokenOutcome.Success(account.name, token)
                }
                @Suppress("DEPRECATION")
                val consentIntent = bundle?.getParcelable<Intent>(AccountManager.KEY_INTENT)
                if (consentIntent != null) {
                    return MicroGTokenOutcome.NeedsConsent(consentIntent)
                }
            } catch (t: Throwable) {
                lastErr = t.message ?: t.javaClass.simpleName
            }
        }
        return MicroGTokenOutcome.Failure(lastErr)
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
