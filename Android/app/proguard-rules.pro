# R8 shrinks, optimizes and obfuscates the release build (Google Play requires it for apps with this much code).
# Keep the names of LionFlow's own classes, so crash logs and anything looked up by name still work.
-keepnames class no.lionflow.** { *; }
-keepattributes SourceFile,LineNumberTable,Signature,*Annotation*,InnerClasses,EnclosingMethod

# MQTT (remote commands to the car): Paho finds its network modules and messages by name.
-keep class org.eclipse.paho.** { *; }
-dontwarn org.eclipse.paho.**

# TLS provider used for the car brands' servers.
-keep class org.conscrypt.** { *; }
-dontwarn org.conscrypt.**

-dontwarn javax.annotation.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-dontwarn com.android.org.conscrypt.**
-dontwarn org.apache.harmony.xnet.provider.jsse.**
