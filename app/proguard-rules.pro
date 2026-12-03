# Preserve JNI bridge and native callback methods called from libferrocore.so
-keep class dev.ferrofoundry.ferrostore.core.FerroNative { *; }
-keep interface dev.ferrofoundry.ferrostore.core.ProgressCallback { *; }
-keepclassmembers class * implements dev.ferrofoundry.ferrostore.core.ProgressCallback {
    public void onProgress(java.lang.String, long, long);
}
