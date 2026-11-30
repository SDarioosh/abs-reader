# kotlinx.serialization
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers @kotlinx.serialization.Serializable class com.absreader.** {
    *** Companion;
    *** INSTANCE;
    kotlinx.serialization.KSerializer serializer(...);
}
# Readium
-keep class org.readium.** { *; }
-keep class com.shockwave.pdfium.** { *; }
-dontwarn org.slf4j.**
# socket.io / engine.io client (live progress updates)
-keep class io.socket.** { *; }
-dontwarn io.socket.**
