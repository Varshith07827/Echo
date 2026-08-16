# Ktor resolves engines and content negotiation reflectively via ServiceLoader.
-keep class io.ktor.** { *; }
-keep class kotlinx.coroutines.** { *; }
-keepclassmembers class io.ktor.** { volatile <fields>; }

# Ktor and its dependencies reference optional JVM-only APIs that are absent on
# Android. They are never reached at runtime; silence the missing-class notes.
-dontwarn org.slf4j.**
-dontwarn io.ktor.network.tls.**
-dontwarn java.lang.management.**
-dontwarn javax.naming.**

# ZXing's core encoder is reached only through our own wrapper.
-keep class com.google.zxing.** { *; }
-dontwarn com.google.zxing.**
