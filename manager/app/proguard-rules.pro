# SurfLoader Manager is a fork of Revenge Manager. The patching stack
# (apksig, zipflinger, BouncyCastle) relies on reflection and optional classes.
-dontwarn javax.naming.**
-dontwarn org.bouncycastle.**
-dontwarn com.android.apksig.**
-keep class dev.surfloader.manager.patcher.** { *; }
-keep class dev.surfloader.manager.updater.** { *; }
-keep class org.bouncycastle.jcajce.provider.** { *; }
