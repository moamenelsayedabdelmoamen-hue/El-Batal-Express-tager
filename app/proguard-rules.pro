# Add project specific ProGuard rules here.
# You can control the set of applied configuration files using the
# proguardFiles setting in build.gradle.
#
# For more details, see
#   http://developer.android.com/guide/developing/tools/proguard.html

# If your project uses WebView with JS, uncomment the following
# and specify the fully qualified class name of the webview interface class:
#-keepclassmembers class fqcn.of.javascript.interface.for.webview {
#   public *;
#}

# Keep source file and line numbers for readable production stack traces
# (deobfuscated with the uploaded mapping.txt in Google Play Console).
-keepattributes SourceFile,LineNumberTable

# Hide original source file names while preserving line numbers.
-renamesourcefileattribute SourceFile

# Jetpack Navigation Compose resolves typed destinations through Kotlin Serialization.
# Keep the names of @Serializable route types stable in optimized release builds.
-keepnames @kotlinx.serialization.Serializable class com.example.**
