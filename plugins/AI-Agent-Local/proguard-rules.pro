# AI Agent Local Plugin ProGuard Rules

# Keep plugin entry point
-keep public class org.appdevforall.codeonthego.plugins.aiagentlocal.plugin.LocalLlmPlugin {
    public <methods>;
}

# Keep the settings fragment: it is instantiated by name from getSettingsFragmentClassName().
-keep public class org.appdevforall.codeonthego.plugins.aiagentlocal.settings.LocalLlmSettingsFragment {
    public <init>(...);
}

# Keep plugin-api interfaces
-keep interface org.appdevforall.codeonthego.plugins.** { *; }

# Keep the JNI surface of the prebuilt llama.cpp library
-keep class android.llama.cpp.** { *; }
-keep class org.appdevforall.codeonthego.llamacpp.** { *; }
