# Add project specific ProGuard rules here.
# You can control the set of applied configuration files using the
# proguardFiles setting in build.gradle.
#
# For more details, see
#   http://developer.android.com/guide/developing/tools/proguard.html

# If your project uses WebView with JS, uncomment the following
# and specify the fully qualified class name to the JavaScript interface
# class:
#-keepclassmembers class fqcn.of.javascript.interface.for.webview {
#   public *;
#}

# Preserve line number information for readable stack traces.
-keepattributes SourceFile,LineNumberTable

# Keep GStreamer Java bridge classes, generated androidmedia helpers, and JNI callbacks.
-keep class org.freedesktop.gstreamer.** { *; }
-keep class com.example.gstreamer.GStreamerBridge { *; }
-keepclassmembers class * {
    native <methods>;
}
