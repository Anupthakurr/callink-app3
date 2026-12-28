# GoCall.AI — R8 Full-Mode Hardening & Narrow Keep Rules

# Aggressive obfuscation & repackaging for app code
-repackageclasses 'g'
-allowaccessmodification
-overloadaggressively
-renamesourcefileattribute SourceFile
-keepattributes Exceptions,InnerClasses,Signature,EnclosingMethod

# Strip all Android log calls from release APKs (keep mapping.txt to retrace crashes)
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
    public static int i(...);
    public static int w(...);
    public static int e(...);
    public static int println(...);
}

# Entry point invoked by name via `app_process` in the shell-UID call-audio daemon.
# Everything it references directly (ShellRuntime, CallAudioEngine, MediaStream, etc.)
# is traced and obfuscated automatically by R8.
-keep class com.callmind.ai.shell.ShellServerMain {
    public static void main(java.lang.String[]);
}

# Custom views instantiated by XML inflation (manifest components are auto-kept by aapt2)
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

# Minimal third-party rules (conscrypt, hiddenapibypass, and pdfbox ship their own consumer rules)
-dontwarn javax.annotation.**
-dontwarn org.openjsse.**
-dontwarn java.lang.invoke.**
-dontwarn sun.misc.**
-dontwarn org.apache.commons.logging.**
-dontwarn com.gemalto.jp2.JP2Decoder
-dontwarn org.bouncycastle.jsse.**
-dontwarn org.bouncycastle.pqc.**

# Keep only BouncyCastle algorithms/providers instantiated dynamically by JCA
-keep class org.bouncycastle.jce.provider.BouncyCastleProvider { public <init>(); }
-keep class org.bouncycastle.jcajce.provider.asymmetric.rsa.** { *; }
-keep class org.bouncycastle.jcajce.provider.digest.SHA256$** { *; }
