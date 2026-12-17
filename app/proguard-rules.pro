# Keep HubActivity.AndroidBridge and its JavascriptInterface methods/annotations under R8 minification
-keepattributes JavascriptInterface,*Annotation*
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
-keep class com.dailygames.hub.HubActivity$AndroidBridge {
    @android.webkit.JavascriptInterface <methods>;
}

# WorkManager's bundled consumer rules already keep ListenableWorker subclasses
# (DailyRefreshWorker, AutoBackupWorker, PagePreloadWorker, GameRecheckWorker).

# Keep Firebase/ML Kit ComponentRegistrars and their no-arg constructors under R8 full mode
# (MlKitComponentDiscoveryService instantiates them reflectively; without <init>(), SharedPrefManager
# is never registered in MlKitContext and GenAI Prompt / OCR fail with NullPointerException).
-keep class * implements com.google.firebase.components.ComponentRegistrar {
    public <init>();
    *;
}

# Keep ML Kit GenAI Prompt / AICore AIDL and Parcelable bindings intact under R8
-keep class com.google.mlkit.genai.** { *; }
-keep class com.google.android.apps.aicore.** { *; }
-keepclassmembers class com.google.android.gms.internal.mlkit_genai_prompt.** {
    public static final android.os.Parcelable$Creator CREATOR;
    <fields>;
}
-keepclassmembers class com.google.android.gms.internal.mlkit_genai_common.** {
    public static final android.os.Parcelable$Creator CREATOR;
    <fields>;
}
-keepclassmembers class * implements android.os.Parcelable {
    public static final ** CREATOR;
}
