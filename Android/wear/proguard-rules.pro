# R8 shrinks, optimizes and obfuscates the release build (Google Play requires it for apps with this much code).
-keepnames class no.lionflow.** { *; }
-keepattributes SourceFile,LineNumberTable,Signature,*Annotation*,InnerClasses,EnclosingMethod
