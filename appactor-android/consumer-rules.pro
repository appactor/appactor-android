-dontwarn com.google.errorprone.annotations.**
-dontwarn javax.annotation.**
-dontwarn sun.misc.Unsafe

# Optional Google Play APIs reached by name from the device identifier bridge.
-if class com.appactor.android.api.AppActor
-keep class com.google.android.gms.ads.identifier.AdvertisingIdClient { public static *** getAdvertisingIdInfo(android.content.Context); }
-if class com.appactor.android.api.AppActor
-keep class com.google.android.gms.ads.identifier.AdvertisingIdClient$Info { public boolean isLimitAdTrackingEnabled(); public java.lang.String getId(); }
-if class com.appactor.android.api.AppActor
-keep class com.google.android.gms.appset.AppSet { public static *** getClient(android.content.Context); }
-if class com.appactor.android.api.AppActor
-keep interface com.google.android.gms.appset.AppSetIdClient { public *** getAppSetIdInfo(); }
-if class com.appactor.android.api.AppActor
-keep class com.google.android.gms.appset.AppSetIdInfo { public java.lang.String getId(); }
-if class com.appactor.android.api.AppActor
-keep class com.google.android.gms.tasks.Tasks { public static *** await(com.google.android.gms.tasks.Task,long,java.util.concurrent.TimeUnit); }
-if class com.appactor.android.api.AppActor
-keepnames class com.google.android.gms.tasks.Task
