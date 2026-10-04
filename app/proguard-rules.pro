# ProGuard / R8 rules for PULSE (Odin 2 Edition)

# 1. Android internal ServiceManager reflection (PServerBinder access)
-dontwarn android.os.ServiceManager
-keep class com.kei.pulse.root.** { *; }

# 2. Kotlinx Serialization keep rules
-keepattributes *Annotation*, InnerClasses, Signature
-dontnote kotlinx.serialization.SerializationKt

-keepclassmembers class * {
    *** Companion;
}
-keepclasseswithmembers class * {
    kotlinx.serialization.KSerializer serializer(...);
}
-keepclassmembers class * implements kotlinx.serialization.KSerializer {
    <fields>;
    <methods>;
}
-keepclassmembers class * {
    @kotlinx.serialization.SerialName <fields>;
}

# 3. Model and data classes serialized to disk or JSON
-keep class com.kei.pulse.model.** { *; }
-keep class com.kei.pulse.data.PowerModel { *; }
-keep class com.kei.pulse.data.ProfileJsonCodec** { *; }
-keep class com.kei.pulse.data.ProfileStorageCodec** { *; }

# 4. Jetpack Compose and Lifecycle
# Rely on Compose's official consumer ProGuard rules from Compose AARs
-dontwarn androidx.compose.**
-keep class androidx.lifecycle.** { *; }
