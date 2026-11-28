# Keep source line numbers for readable crash stacktraces in AppLog
-keepattributes SourceFile,LineNumberTable,*Annotation*,Signature,InnerClasses,EnclosingMethod

# Native C QuickJS JNI bridge (libquickjs.so)
-keep class app.cash.quickjs.** { *; }
-dontwarn app.cash.quickjs.**

# Preserve Java classpath resources (e.g. douyin/webmssdk.js)
-keepdirectories douyin
-keepdirectories douyin/**

# kotlinx.serialization models & generated serializers
-keepattributes RuntimeVisibleAnnotations,AnnotationDefault
-if @kotlinx.serialization.Serializable class **
-keepclassmembers class <1> {
    static <1>$Companion Companion;
}
-if @kotlinx.serialization.Serializable class ** {
    static **$* *;
}
-keepclassmembers class <2>$<3> {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class cattv.**$$serializer { *; }
-keepclassmembers class cattv.** {
    *** Companion;
}

# Ktor client & embedded LAN sync CIO server
-keep class io.ktor.** { *; }
-dontwarn io.ktor.**
-dontwarn org.slf4j.**
-dontwarn kotlinx.coroutines.debug.**
-dontwarn java.lang.instrument.**
-dontwarn javax.naming.**
-dontwarn sun.misc.**

# OkHttp / Okio / Conscrypt optional platform classes
-dontwarn okhttp3.internal.platform.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# ZXing QR scanner activities
-keep class com.journeyapps.barcodescanner.** { *; }
-keep class com.google.zxing.** { *; }
-keep class cattv.ui.system.PortraitCaptureActivity { *; }

# Media3 VideoEffects reflective factory lookup (`ExoPlayer.setVideoEffects`)
-keep class androidx.media3.effect.** { *; }
-dontwarn androidx.media3.effect.**
