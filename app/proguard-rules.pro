# GoCall.AI — R8 Hardening & Obfuscation Rules

# Aggressive obfuscation & repackaging for our own code
-repackageclasses 'g'
-allowaccessmodification
-overloadaggressively
-renamesourcefileattribute SourceFile
-keepattributes Exceptions,InnerClasses,Signature,EnclosingMethod

# Strip verbose/debug/info logs from release APKs
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
    public static int i(...);
}

# Keep shell-UID audio daemon entry point invoked via `app_process`
-keep class com.callmind.ai.shell.ShellServerMain {
    public static void main(java.lang.String[]);
}
-keep class com.callmind.ai.shell.ShellRuntime { *; }
-keep class com.callmind.ai.audio.CallAudioEngine { *; }
-keep class com.callmind.ai.audio.CallAudioEngine$Target { *; }
-keep class com.callmind.ai.audio.MediaStream { *; }

# Keep Android entry points (also auto-kept from Manifest)
-keep class com.callmind.ai.CallMindApplication { *; }
-keep class com.callmind.ai.telecom.CallMindInCallService { *; }
-keep class com.callmind.ai.backend.LocalBackendService { *; }
-keep class com.callmind.ai.shell.PairingService { *; }
-keep class com.callmind.ai.shell.BootReceiver { *; }
-keep class com.callmind.ai.ui.VoicePulseView {
    public <init>(android.content.Context);
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
}
-keep class com.callmind.ai.ui.GoCallSplashView {
    public <init>(android.content.Context);
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
}

# OkHttp / Okio
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**
-dontwarn org.bouncycastle.**

# libadb-android + Conscrypt + HiddenApiBypass + BouncyCastle
-keep class io.github.muntashirakon.adb.** { *; }
-keep class org.conscrypt.** { *; }
-keep class org.lsposed.hiddenapibypass.** { *; }
-keep class org.bouncycastle.** { *; }
-dontwarn io.github.muntashirakon.adb.**
-dontwarn org.bouncycastle.**
-dontwarn java.lang.invoke.**
-dontwarn sun.misc.**

# pdfbox-android (uses resource/CMap loading & reflection)
-keep class com.tom_roush.pdfbox.** { *; }
-keep class com.tom_roush.fontbox.** { *; }
-keep class com.tom_roush.harmony.** { *; }
-dontwarn com.tom_roush.**
-dontwarn org.apache.commons.logging.**
