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

# Uncomment this to preserve the line number information for
# debugging stack traces.
#-keepattributes SourceFile,LineNumberTable

# If you keep the line number information, uncomment this to
# hide the original source file name.
#-renamesourcefileattribute SourceFile

# Cronet (HTTP/3 / QUIC, core/H3Stream.java): the API is looked up by Play services' implementation by name
-keep class org.chromium.net.** { *; }
-dontwarn org.chromium.net.**
-keep class com.google.android.gms.net.** { *; }

# ---------------------------------------------------------------------------
# Hardening: make a decompiled/rebuilt APK as unreadable and as fragile to
# patch as possible, on top of the shrinking/obfuscation isMinifyEnabled
# already turns on.
# ---------------------------------------------------------------------------

# Strip all debugging breadcrumbs from the release build: no original file
# names, no line numbers, no local variable/parameter names survive.
-renamesourcefileattribute ""
-keepattributes !SourceFile,!LineNumberTable,!LocalVariableTable,!LocalVariableTypeTable

# Obfuscate as hard as R8 allows: repackage every class into one flat,
# meaninglessly-named package instead of mirroring com.ajkvpn.kh.*, merge
# interfaces/classes where possible, and don't preserve access modifiers
# (public/private boundaries get scrambled too), which defeats most
# decompiler "clean reconstruction" heuristics and name-based patch scripts.
-repackageclasses 'o'
-allowaccessmodification
-overloadaggressively
-flattenpackagehierarchy
-mergeinterfacesaggressively
-optimizationpasses 5

# Remove any logging left in release code paths so tampered/instrumented
# builds can't be guided by Logcat output.
-assumenosideeffects class android.util.Log {
    public static *** v(...);
    public static *** d(...);
    public static *** i(...);
    public static *** w(...);
    public static *** e(...);
}

# Keep just enough for the app to actually run: Kotlin metadata (so
# reflection-free Kotlin features keep working), and the generated
# ViewBinding classes, which are looked up by generated inflate() calls.
-keep class kotlin.Metadata { *; }
-keep class com.ajkvpn.kh.databinding.** { *; }
-dontwarn kotlin.**
# Rust core (libajkcore.so): the JNI symbols are Java_com_ajkvpn_kh_core_RustCore_<method>, so neither the class
# nor its native methods may be renamed, moved or removed.
-keep class com.ajkvpn.kh.core.RustCore {
    native <methods>;
}
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}
