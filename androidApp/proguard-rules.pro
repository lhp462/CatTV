# Keep source line numbers for readable crash stacktraces in AppLog / CrashFileLogger
-keepattributes SourceFile,LineNumberTable,*Annotation*,Signature,InnerClasses,EnclosingMethod

# Native C QuickJS JNI bridge (libquickjs.so)
-keep class app.cash.quickjs.** { *; }
-dontwarn app.cash.quickjs.**

# Preserve Java classpath resources (e.g. douyin/webmssdk.js)
-keepdirectories douyin
-keepdirectories douyin/**

# Ktor ServiceLoader extensions & optional JVM/desktop dependencies
# (ktor.pro consumer rules already keep volatile fields & HttpClientEngineContainer)
-keep class * implements io.ktor.serialization.kotlinx.KotlinxSerializationExtensionProvider { <init>(); }
-dontwarn io.ktor.**
-dontwarn org.fusesource.jansi.**
-dontwarn com.typesafe.config.**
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

# ZXing QR scanner entrypoints & XML-inflated views
-keep class cattv.ui.system.PortraitCaptureActivity { *; }
-keep class com.journeyapps.barcodescanner.CaptureActivity { <init>(); }
-keep class com.journeyapps.barcodescanner.BarcodeView {
  public <init>(android.content.Context);
  public <init>(android.content.Context, android.util.AttributeSet);
  public <init>(android.content.Context, android.util.AttributeSet, int);
}
-keep class com.journeyapps.barcodescanner.DecoratedBarcodeView {
  public <init>(android.content.Context);
  public <init>(android.content.Context, android.util.AttributeSet);
  public <init>(android.content.Context, android.util.AttributeSet, int);
}
-keep class com.journeyapps.barcodescanner.ViewfinderView {
  public <init>(android.content.Context, android.util.AttributeSet);
}

# Custom Media3 player components & reflective VideoEffects pipeline entrypoints
# (media3-exoplayer consumer rules also conditionally keep SingleInputVideoGraph & DefaultVideoFrameProcessor)
-keep class cattv.ui.player.VideoEnhanceGlEffect { *; }
-keep class cattv.ui.player.HevcFlvExtractor { *; }
-if class * implements androidx.media3.exoplayer.ExoPlayer {
  public void setVideoEffects(java.util.List);
}
-keepclasseswithmembers class androidx.media3.effect.DefaultVideoFrameProcessor$Factory$Builder {
  <init>();
  androidx.media3.effect.DefaultVideoFrameProcessor$Factory build();
}
-if class * implements androidx.media3.exoplayer.ExoPlayer {
  public void setVideoEffects(java.util.List);
}
-keepclasseswithmembers class androidx.media3.effect.SingleInputVideoGraph$Factory {
  <init>(androidx.media3.common.VideoFrameProcessor$Factory);
}
-dontwarn androidx.media3.effect.**
