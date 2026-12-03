# Project-specific ProGuard rules.
-keepattributes *Annotation*
-dontwarn org.conscrypt.**
-dontwarn okhttp3.**
-dontwarn okio.**

# Phone control: Android binds this by name from the manifest.
-keep class com.alphaai.assistant.AlphaAccessibilityService { *; }
-keep class * extends android.accessibilityservice.AccessibilityService { *; }
