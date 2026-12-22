# Plugin classes are instantiated and called by the IDE via reflection.
-keep class com.appdevforall.python.plugin.** { *; }

# Keep the plugin API surface the IDE binds against.
-keep class org.appdevforall.codeonthego.plugins.** { *; }
