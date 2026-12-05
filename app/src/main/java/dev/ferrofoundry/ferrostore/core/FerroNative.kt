package dev.ferrofoundry.ferrostore.core

interface ProgressCallback {
    fun onProgress(message: String, current: Long, total: Long)
}

object FerroNative {
    init {
        System.loadLibrary("ferrocore")
    }

    external fun nativeProbeAdb(
        keyDir: String,
        host: String,
        port: Int,
        callback: ProgressCallback?
    ): String

    external fun nativeInstallLocalApk(
        keyDir: String,
        host: String,
        port: Int,
        apkPath: String
    ): String

    external fun nativeCancelInstall(jobId: Long)

    external fun nativeEnsureOverlayPermission(
        keyDir: String,
        host: String,
        port: Int
    ): String

    external fun nativeDownloadAndInstall(
        jobId: Long,
        keyDir: String,
        host: String,
        port: Int,
        url: String,
        sha256: String,
        expectedSize: Long,
        cacheDir: String,
        callback: ProgressCallback?
    ): String

    external fun nativeUninstallPackage(
        keyDir: String,
        host: String,
        port: Int,
        packageName: String
    ): String

    external fun nativeSetAspectSafeMode(
        keyDir: String,
        host: String,
        port: Int,
        allowResize: Boolean
    ): String

    external fun nativeResetDisplayCompat(
        keyDir: String,
        host: String,
        port: Int
    ): String

    external fun nativeLaunchWithCompatMode(
        keyDir: String,
        host: String,
        port: Int,
        packageName: String,
        mode: String
    ): String

    external fun nativeForceStopPackage(
        keyDir: String,
        host: String,
        port: Int,
        packageName: String
    ): String

    external fun nativeSyncFDroidRepo(
        repoName: String,
        baseUrl: String,
        sdkInt: Int,
        abisCsv: String,
        callback: ProgressCallback?
    ): String

    external fun nativeSyncMultiForgeRepos(
        reposJson: String,
        abisCsv: String,
        callback: ProgressCallback?
    ): String

    external fun nativeParseObtainiumJson(rawJson: String): String

    external fun nativeAcquireAuroraSession(
        dispenserUrl: String,
        model: String,
        sdkInt: Int,
        abisCsv: String
    ): String

    external fun nativeExchangeGoogleToken(
        email: String,
        aasToken: String,
        gsfId: String,
        sdkInt: Int
    ): String

    external fun nativePlaySearch(
        authToken: String,
        gsfId: String,
        query: String,
        sdkInt: Int,
        abisCsv: String
    ): String

    external fun nativeSearchVerifiedApks(
        query: String,
        abisCsv: String
    ): String

    external fun nativePlayDetails(
        authToken: String,
        gsfId: String,
        packageName: String,
        sdkInt: Int,
        abisCsv: String
    ): String

    external fun nativePlayInstall(
        jobId: Long,
        keyDir: String,
        host: String,
        port: Int,
        authToken: String,
        gsfId: String,
        packageName: String,
        versionCode: Long,
        sdkInt: Int,
        abisCsv: String,
        cacheDir: String,
        callback: ProgressCallback?
    ): String

    external fun nativeFetchVerifiedDetails(
        packageName: String,
        abisCsv: String
    ): String

    external fun nativeInstallVerifiedApp(
        jobId: Long,
        keyDir: String,
        host: String,
        port: Int,
        packageName: String,
        fallbackUrl: String,
        fallbackSha256: String,
        fallbackSize: Long,
        abisCsv: String,
        cacheDir: String,
        callback: ProgressCallback?
    ): String
}
