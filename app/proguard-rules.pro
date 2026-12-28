# Keep JNI classes and native methods for Xray-core, hev-socks5-tunnel, and AmneziaWG
-keep class libXray.** { *; }
-keep class go.** { *; }
-keep class org.amnezia.awg.** { *; }
-keepclasseswithmembernames class * {
    native <methods>;
}
-dontwarn libXray.**
-dontwarn org.amnezia.awg.**
