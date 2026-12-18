#!/system/bin/sh
cd /data/user/0/dev.silver.shell/files || exit 2
APK_PATH=$(pm path dev.silver.shell 2>/dev/null | head -n 1 | sed 's/^package://')
if [ -n "$APK_PATH" ]; then
  export NATIVE_LIB_DIR=$(dirname "$APK_PATH")/lib/arm64
fi
export PROBE_STUB_LIB=$PWD/libsilver_aosp_stubs.so
export ANDROID_DATA=$PWD
chmod 444 "$PWD/system_server_probe.dex" "$PWD/local_bootstrap_stubs.dex" "$PWD/services_classes2.dex" "$PWD/services_classes3.dex" "$PWD/doublecheck_patch.dex" "$PWD/sui_patch.dex" 2>/dev/null || true
export CLASSPATH=$PWD/system_server_probe.dex:/system/framework/services.jar:$PWD/services_classes2.dex:$PWD/services_classes3.dex:/system/framework/org.lineageos.platform.jar:/apex/com.android.configinfrastructure/javalib/service-configinfrastructure.jar:/apex/com.android.configinfrastructure/javalib/framework-configinfrastructure.jar:/apex/com.android.art/javalib/service-art.jar:/apex/com.android.crashrecovery/javalib/service-crashrecovery.jar:/apex/com.android.permission/javalib/service-permission.jar:/apex/com.android.permission/javalib/framework-permission-s.jar:$PWD/local_bootstrap_stubs.dex:/apex/com.android.adservices/javalib/service-sdksandbox.jar:/apex/com.android.adservices/javalib/service-adservices.jar:/apex/com.android.ondevicepersonalization/javalib/service-ondevicepersonalization.jar:/apex/com.android.appsearch/javalib/service-appsearch.jar:/apex/com.android.compos/javalib/service-compos.jar:/apex/com.android.media/javalib/service-media-s.jar:/apex/com.android.healthfitness/javalib/service-healthfitness.jar:/apex/com.android.virt/javalib/service-virtualization.jar
exec timeout -s KILL ${1:-50} /system/bin/app_process64 -Xhidden-api-policy:disabled /system/bin SystemServerProbe
