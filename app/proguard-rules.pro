# Keep Kotlinx Serialization generated classes and reflection metadata
-keepattributes *Annotation*, InnerClasses, Signature, RuntimeVisibleAnnotations, AnnotationDefault
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class io.github.mathumaker.yaps.**$$serializer { *; }
-keepclassmembers class io.github.mathumaker.yaps.** {
    *** Companion;
}
-keepclasseswithmembers class io.github.mathumaker.yaps.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keepclassmembers enum io.github.mathumaker.yaps.** {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}
-keep @kotlinx.serialization.Serializable class io.github.mathumaker.yaps.core.link.** { *; }
# Keep OpenCV & native JNI methods
-keep class org.opencv.** { *; }
-keep class io.github.mathumaker.yaps.core.cv.NativeCvBridge { *; }
