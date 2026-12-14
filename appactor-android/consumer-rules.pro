# AppActor does not rely on reflection-heavy public APIs, so consumers do not
# need aggressive keep rules by default.
#
# Preserve Kotlin metadata and generic signatures so coroutine stack traces and
# public model types remain readable after minification.
-keepattributes Signature, InnerClasses, EnclosingMethod, RuntimeVisibleAnnotations, RuntimeInvisibleAnnotations
-dontwarn com.google.errorprone.annotations.**

# Optional Play Services entry points used by collectDeviceIdentifiers().
-keep class com.google.android.gms.ads.identifier.AdvertisingIdClient { public static *** getAdvertisingIdInfo(android.content.Context); }
-keep class com.google.android.gms.ads.identifier.AdvertisingIdClient$Info { public boolean isLimitAdTrackingEnabled(); public java.lang.String getId(); }
-keep class com.google.android.gms.appset.AppSet { public static *** getClient(android.content.Context); }
-keep interface com.google.android.gms.appset.AppSetIdClient { public *** getAppSetIdInfo(); }
-keep class com.google.android.gms.appset.AppSetIdInfo { public java.lang.String getId(); }
-keep class com.google.android.gms.tasks.Tasks { public static *** await(com.google.android.gms.tasks.Task,long,java.util.concurrent.TimeUnit); }
-keepnames class com.google.android.gms.tasks.Task
