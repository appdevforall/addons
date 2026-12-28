-keep class com.appdevforall.pair.plugin.PairPlugin { *; }
-keep class org.appdevforall.codeonthego.plugins.** { *; }
-keep class org.java_websocket.** { *; }
-keep class * implements org.appdevforall.codeonthego.plugins.IPlugin { *; }
-keepclassmembers class * {
    @org.greenrobot.eventbus.Subscribe <methods>;
}
