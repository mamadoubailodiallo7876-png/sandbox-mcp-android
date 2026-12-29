# Keep Shizuku UserService, AIDL, and provider classes
-keep class com.sandboxmcp.app.IShellService { *; }
-keep class com.sandboxmcp.app.IShellService$Stub { *; }
-keep class com.sandboxmcp.app.ShellService { *; }
-keep class rikka.shizuku.** { *; }
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod

# Keep kotlinx.serialization models and generated serializers
-keepattributes RuntimeVisibleAnnotations,AnnotationDefault
-keepclassmembers class com.sandboxmcp.app.NotificationItem { *; }
-keepclassmembers class com.sandboxmcp.app.CommandResult { *; }
-keepclassmembers class com.sandboxmcp.app.AppInfo { *; }
-keep class com.sandboxmcp.app.NotificationItem$$serializer { *; }
-keep class com.sandboxmcp.app.CommandResult$$serializer { *; }
-keep class com.sandboxmcp.app.AppInfo$$serializer { *; }
-keep,includedescriptorclasses class com.sandboxmcp.app.**$$serializer { *; }
-keepclassmembers class kotlinx.serialization.json.** { *; }
-keepclassmembers class * {
    kotlinx.serialization.KSerializer serializer(...);
}

# OkHttp / Ktor / Coroutines optional JVM references
-dontwarn org.slf4j.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-dontwarn javax.naming.**
-dontwarn java.lang.management.**
-dontwarn com.typesafe.config.**
-dontwarn io.netty.**
-dontwarn sun.misc.**
-dontwarn org.jetbrains.kotlin.daemon.**
-dontwarn kotlinx.coroutines.debug.**
