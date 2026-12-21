# Keep kotlinx.serialization generated serializers.
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.**
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class dev.pocketagent.app.**$$serializer { *; }
-keepclassmembers class dev.pocketagent.app.** {
    *** Companion;
}
-keepclasseswithmembers class dev.pocketagent.app.** {
    kotlinx.serialization.KSerializer serializer(...);
}
