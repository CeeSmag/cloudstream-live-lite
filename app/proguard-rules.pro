# CloudStream Live Lite — R8 / ProGuard Rules
# Preserves the full binary ABI loaded dynamically by external .cs3 Kotlin plugins
# (specifically ashtar300/cloudstream-arabic-live and compatible Live TV plugins).

-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod,RuntimeVisibleAnnotations
-keep class kotlin.Metadata { *; }

# Keep Kotlin stdlib, coroutines & OkHttp un-obfuscated because .cs3 plugins
# are compiled separately and link dynamically against host Kotlin/OkHttp classes at runtime.
# Exclude kotlin.reflect.** (~5 MB raw) so the release APK stays lean & single-DEX!
-keep class !kotlin.reflect.**,kotlin.** { *; }
-keep class kotlinx.coroutines.** { *; }
-keep class okhttp3.** { *; }
-keep class okio.** { *; }

# Keep CloudStream plugin & MainAPI binary contract intact for PathClassLoader plugins
-keep class com.lagradost.cloudstream3.MainAPI { *; }
-keep class com.lagradost.cloudstream3.MainAPIKt { *; }
-keep class com.lagradost.cloudstream3.MainActivityKt { *; }
-keep class com.lagradost.cloudstream3.APIHolder { *; }
-keep class com.lagradost.cloudstream3.HomePageList { *; }
-keep class com.lagradost.cloudstream3.HomePageResponse { *; }
-keep class com.lagradost.cloudstream3.MainPageData { *; }
-keep class com.lagradost.cloudstream3.MainPageRequest { *; }
-keep class com.lagradost.cloudstream3.SearchResponse { *; }
-keep class com.lagradost.cloudstream3.LiveSearchResponse { *; }
-keep class com.lagradost.cloudstream3.LoadResponse { *; }
-keep class com.lagradost.cloudstream3.LoadResponse$* { *; }
-keep class com.lagradost.cloudstream3.LiveStreamLoadResponse { *; }
-keep class com.lagradost.cloudstream3.SubtitleFile { *; }
-keep class com.lagradost.cloudstream3.TvType { *; }
-keep class com.lagradost.cloudstream3.ProviderType { *; }
-keep class com.lagradost.cloudstream3.VPNStatus { *; }
-keep class com.lagradost.cloudstream3.SearchQuality { *; }
-keep class com.lagradost.cloudstream3.DubStatus { *; }
-keep class com.lagradost.cloudstream3.plugins.** { *; }
-keep class com.lagradost.cloudstream3.utils.ExtractorLink { *; }
-keep class com.lagradost.cloudstream3.utils.ExtractorLinkType { *; }
-keep class com.lagradost.cloudstream3.utils.Qualities { *; }
-keep class com.lagradost.cloudstream3.utils.ExtractorApi { *; }
-keep class com.lagradost.cloudstream3.utils.ExtractorApiKt { *; }
-keep class com.lagradost.cloudstream3.utils.AppUtils { *; }
-keep class com.lagradost.cloudstream3.mvvm.** { *; }

# Keep NiceHttp (called via `app.get(...)` by ArabicLiveTVProvider)
-keep class com.lagradost.nicehttp.** { *; }

# Keep JSON serialization (kotlinx.serialization + Jackson fallback)
-keep class com.lagradost.cloudstream3.ui.settings.extensions.RepositoryData { *; }
-keep class com.lagradost.cloudstream3.ui.settings.extensions.RepositoryData$* { *; }
-keep class com.lagradost.cloudstream3.utils.DataStoreHelper$PosDur { *; }
-keep class com.lagradost.cloudstream3.utils.InAppUpdater$* { *; }
-keep @kotlinx.serialization.Serializable class * { *; }
-keepclassmembers class * {
    static ** Companion;
    public kotlinx.serialization.KSerializer serializer(...);
}
-keep class com.fasterxml.jackson.** { *; }
-keepclassmembers class * {
    @com.fasterxml.jackson.annotation.JsonProperty <fields>;
    @com.fasterxml.jackson.annotation.JsonProperty <methods>;
}

# Suppress optional transitive warnings
-dontwarn org.conscrypt.**
-dontwarn javax.annotation.**
-dontwarn java.nio.file.**
-dontwarn org.codehaus.mojo.animal_sniffer.**
-dontwarn org.slf4j.**
-dontwarn kotlin.reflect.jvm.internal.**
-dontwarn com.google.re2j.**
-dontwarn org.jsoup.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-dontwarn java.lang.invoke.StringConcatFactory
-dontwarn kotlinx.coroutines.debug.**
-dontwarn java.beans.**
-dontwarn javax.xml.**
-dontwarn org.w3c.dom.**
