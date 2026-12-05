# kotlinx.serialization
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.**
-keepclassmembers @kotlinx.serialization.Serializable class dev.pdsl.reader.** {
    *** Companion;
    kotlinx.serialization.KSerializer serializer(...);
}
# Ktor / OkHttp
-dontwarn org.slf4j.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
# junrar
-dontwarn org.apache.commons.vfs2.**
-keep class com.github.junrar.** { *; }
# Readium
-keep class org.readium.** { *; }
-dontwarn org.readium.**
