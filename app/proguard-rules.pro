# Starter R8 rules. Every block exists because a minified build broke without it. Delete blocks for libraries you do not use.
# After editing: build assembleRelease and run templates/scripts/check-release-dex.sh. Never trust a green unit-test run.

# kotlinx.serialization: keep the generated serializers of our @Serializable DTOs (replace the package).
-keepattributes *Annotation*, InnerClasses, Signature, RuntimeVisibleAnnotations
-dontnote kotlinx.serialization.**
-keep,includedescriptorclasses class dev.dickey.hearth.model.**$$serializer { *; }
-keepclassmembers class dev.dickey.hearth.model.** { *** Companion; }
-keepclasseswithmembers class dev.dickey.hearth.model.** { kotlinx.serialization.KSerializer serializer(...); }

# Retrofit (only if used): keep annotated interface methods + generic signatures.
-keepattributes Exceptions
-if interface * { @retrofit2.http.* <methods>; }
-keep,allowobfuscation interface <1>
-keep,allowobfuscation,allowshrinking class kotlin.coroutines.Continuation
-dontwarn javax.annotation.**
-dontwarn org.codehaus.mojo.animal_sniffer.IgnoreJRERequirement

# OkHttp optional TLS providers.
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# Plain-Java libraries that create classes by name (Class.forName / ServiceLoader). Example that crash-looped a release:
# Eclipse Paho MQTT. R8 sees no caller, strips the no-arg constructors -> ExceptionInInitializerError on first use.
# -keep class org.eclipse.paho.client.mqttv3.** { *; }
# -dontwarn org.eclipse.paho.**

# Components the system or a library instantiates by name from the manifest or a work request (R8 sees no caller).
-keep class * extends androidx.glance.appwidget.GlanceAppWidgetReceiver { <init>(); }
-keep class * extends androidx.glance.appwidget.action.ActionCallback { <init>(); }
-keep class * extends androidx.work.ListenableWorker { <init>(android.content.Context, androidx.work.WorkerParameters); }
-keep class * extends android.service.quicksettings.TileService { <init>(); }
# One line per manifest receiver / service / activity you add that is not covered above, e.g. the updater's install receiver:
-keep class dev.dickey.hearth.update.UpdateInstallReceiver { <init>(); }
# Created by the system from a notification button.
-keep class dev.dickey.hearth.notify.QuestionReceiver { <init>(); }
-keep class dev.dickey.hearth.notify.ReplyReceiver { <init>(); }

# Mermaid page talks to this object by name from JavaScript.
-keepclassmembers class dev.dickey.hearth.reply.MermaidRenderer$Bridge { @android.webkit.JavascriptInterface <methods>; }

# WorkManager (pulled in by Glance) opens its Room database by name: Room finds WorkDatabase_Impl with Class.forName and calls its no-arg
# constructor. R8 sees no caller, renames it, and the app dies in androidx.startup before any screen (1.12.0 crash on launch).
-keep class * extends androidx.room.RoomDatabase { <init>(); }
-keep class androidx.work.impl.WorkDatabase_Impl { *; }
-keep class androidx.work.impl.model.** { *; }
-keep class androidx.room.** { *; }
-keep class androidx.work.impl.WorkDatabase { *; }
-dontwarn androidx.room.paging.**
# WorkManager creates its input mergers by name (Class.newInstance). Without this every work request, including the one Glance uses to draw
# a widget, fails with "Could not create Input Merger" and the widget stays blank.
-keep class * extends androidx.work.InputMerger { <init>(); }
-keep class androidx.glance.appwidget.** extends androidx.work.ListenableWorker { <init>(...); }
# Glance finds each widget through its receiver class. The two receivers differ only in which widget they return, so R8 merged them and the
# "Hearth now" widget drew the shortcuts. Keep the receivers and widgets as separate classes.
-keep class dev.dickey.hearth.widget.ActionsWidgetReceiver { *; }
-keep class dev.dickey.hearth.widget.LiveWidgetReceiver { *; }
-keep class dev.dickey.hearth.widget.ActionsWidget { *; }
-keep class dev.dickey.hearth.widget.LiveWidget { *; }
