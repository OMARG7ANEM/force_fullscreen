# Keep Shizuku UserService, AIDL interfaces, and Shizuku provider intact under R8
-keep class com.fullstage.tablet.IShellService { *; }
-keep class com.fullstage.tablet.IShellService$** { *; }
-keep class com.fullstage.tablet.engine.ShellService { *; }
-keep class rikka.shizuku.** { *; }
-keep class dev.rikka.** { *; }
-dontwarn rikka.shizuku.**
-dontwarn dev.rikka.**

# Keep Android service & application entry points
-keep class com.fullstage.tablet.FullStageApp { *; }
-keep class com.fullstage.tablet.service.** { *; }

# Keep ALL kotlinx.serialization data models, enums (names must stay intact for JSON & DataStore), and serializers
-keepattributes *Annotation*, InnerClasses, Signature
-dontnote kotlinx.serialization.AnnotationsKt
-keep class com.fullstage.tablet.data.** { *; }
-keep enum com.fullstage.tablet.data.** { *; }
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
