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

    external fun nativeDownloadAndInstall(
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

    external fun nativeSyncGitHubRepos(
        reposJson: String,
        abisCsv: String,
        callback: ProgressCallback?
    ): String

    external fun nativeTestAuroraDispenser(
        dispenserUrl: String,
        model: String,
        sdkInt: Int,
        abisCsv: String
    ): String
}
