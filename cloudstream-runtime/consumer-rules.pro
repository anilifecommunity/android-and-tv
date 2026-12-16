# External .cs3 bytecode links to the SDK by its published names and descriptors.
-keep class com.lagradost.** { *; }
-keep class cc.anilife.runtime.** { *; }
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod

# Plugins also call these SDK dependencies directly, including reflective JSON models.
-keep class com.fasterxml.jackson.** { *; }
-keep class org.jsoup.** { *; }
-keep class org.mozilla.javascript.** { *; }
-keep class com.fleeksoft.ksoup.** { *; }
-keep class com.uwetrottmann.tmdb2.** { *; }
-keep class org.schabi.newpipe.extractor.** { *; }
-keep class me.xdrop.** { *; }
-keep class okhttp3.** { *; }
-keep class okio.** { *; }
-keep class io.ktor.** { *; }
-keep class kotlin.** { *; }
-keep class kotlinx.atomicfu.** { *; }
-keep class kotlinx.coroutines.** { *; }
-keep class kotlinx.serialization.** { *; }
-keep class kotlinx.datetime.** { *; }
-keep class dev.whyoleg.cryptography.** { *; }
-keep class retrofit2.** { *; }
-keep class com.google.gson.** { *; }
-keep class com.grack.nanojson.** { *; }

# Optional JVM-only Rhino/Jsoup engines are unavailable on Android.
-dontwarn java.beans.**
-dontwarn javax.script.**
-dontwarn com.google.re2j.**
# Rhino's JVM bytecode optimizer is unused in Android interpreted mode.
-dontwarn jdk.dynalink.**
# Ktor's optional JVM debugger probe catches missing management classes.
-dontwarn java.lang.management.ManagementFactory
-dontwarn java.lang.management.RuntimeMXBean
