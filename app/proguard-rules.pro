# Preserve domain models for Gson JSON serialization
-keep class com.craftglass.mcserver.model.** { *; }

# Keep Gson annotations and TypeToken subclasses
-keepattributes Signature
-keepattributes *Annotation*
-keep class com.google.gson.reflect.TypeToken { *; }
-keep class * extends com.google.gson.reflect.TypeToken

# OkHttp / Okio
-dontwarn okhttp3.**
-dontwarn okio.**

# Apache Commons Compress optional codecs not bundled on Android
-dontwarn org.apache.commons.compress.**
-dontwarn com.github.luben.zstd.**
-dontwarn org.brotli.dec.**
