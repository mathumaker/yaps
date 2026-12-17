# Keep JNI bridge methods for libyaps_native.so
-keep class io.github.mathumaker.yaps.core.cv.NativeCvBridge {
    native <methods>;
}
-keep class org.opencv.** { *; }
