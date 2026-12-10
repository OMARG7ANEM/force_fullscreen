# Keep Shizuku UserService & AIDL interfaces intact under R8
-keep class com.fullstage.tablet.IShellService { *; }
-keep class com.fullstage.tablet.IShellService$** { *; }
-keep class com.fullstage.tablet.engine.ShellService { *; }
-keep class rikka.shizuku.** { *; }

# Keep kotlinx.serialization models
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.fullstage.tablet.data.**$$serializer { *; }
-keepclassmembers class com.fullstage.tablet.data.** {
    *** Companion;
}
-keepclasseswithmembers class com.fullstage.tablet.data.** {
    kotlinx.serialization.KSerializer serializer(...);
}
