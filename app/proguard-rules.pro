# Keep kotlinx.serialization models & generated serializers
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.custom.gmapsbridge.parser.**$$serializer { *; }
-keep,includedescriptorclasses class com.custom.gmapsbridge.service.**$$serializer { *; }
-keepclassmembers class com.custom.gmapsbridge.parser.** {
    *** Companion;
}
-keepclassmembers class com.custom.gmapsbridge.service.** {
    *** Companion;
}
-keepclasseswithmembers class com.custom.gmapsbridge.parser.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keepclasseswithmembers class com.custom.gmapsbridge.service.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# BouncyCastle TLS self-signed cert generation
-dontwarn org.bouncycastle.**
-keep class org.bouncycastle.** { *; }
