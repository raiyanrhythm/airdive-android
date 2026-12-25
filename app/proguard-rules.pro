# AirDive ProGuard / R8 rules
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt

-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.airdive.agent.model.**$$serializer { *; }
-keepclassmembers class com.airdive.agent.model.** {
    *** Companion;
}
-keepclasseswithmembers class com.airdive.agent.model.** {
    kotlinx.serialization.KSerializer serializer(...);
}
