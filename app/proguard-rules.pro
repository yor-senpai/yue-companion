-keepattributes *Annotation*
-keepclassmembers class com.uacompanion.riko.** {
    @android.webkit.JavascriptInterface <methods>;
}
-keep class androidx.credentials.** { *; }
-keep class com.google.android.libraries.identity.googleid.** { *; }
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
