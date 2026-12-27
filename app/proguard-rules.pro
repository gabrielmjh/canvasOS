-keep class dadb.** { *; }
-dontwarn org.bouncycastle.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**

# Local addition: the Apple TV Remote bridge. KeyHelper is started by name from the debug shell.
-keep class com.getisolated.canvasos.KeyHelper { public static void main(java.lang.String[]); }
-dontwarn org.bouncycastle.**
