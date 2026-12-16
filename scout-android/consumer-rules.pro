# Keep Scout public API + JNI entry points
-keep class io.base14.scout.android.Scout { *; }
-keep class io.base14.scout.android.ScoutConfig { *; }
-keepclasseswithmembernames class * {
    native <methods>;
}
# Ktor (through scout-core) references JVM-only debugger detection; R8 fails an app's
# release build on these missing classes otherwise.
-dontwarn java.lang.management.ManagementFactory
-dontwarn java.lang.management.RuntimeMXBean
