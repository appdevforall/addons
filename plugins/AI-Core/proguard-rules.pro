# AI Core Plugin ProGuard Rules

# Keep plugin entry point
-keep public class org.appdevforall.codeonthego.plugins.aicore.plugin.AiCorePlugin {
    public <methods>;
}

# Keep LlmInferenceService implementation
-keep public class org.appdevforall.codeonthego.plugins.aicore.services.LlmInferenceServiceImpl {
    public <methods>;
}

# Keep the settings fragment: it is instantiated by name from the fragmentClassName this plugin
# hands the host for its Preferences entry.
-keep public class org.appdevforall.codeonthego.plugins.aicore.fragments.AiSettingsFragment {
    public <init>(...);
}

# Keep plugin-api interfaces
-keep interface org.appdevforall.codeonthego.plugins.** { *; }
