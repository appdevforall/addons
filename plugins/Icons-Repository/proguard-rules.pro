# Add project specific ProGuard rules here.
# You can control the set of applied configuration files using the
# proguardFiles setting in build.gradle.kts.

# Keep plugin main class
-keep class * implements org.appdevforall.codeonthego.plugins.api.IPlugin { *; }

# Keep all extension implementations
-keep class * implements org.appdevforall.codeonthego.plugins.api.extensions.UIExtension { *; }
-keep class * implements org.appdevforall.codeonthego.plugins.api.extensions.EditorTabExtension { *; }
-keep class * implements org.appdevforall.codeonthego.plugins.api.extensions.DocumentationExtension { *; }
-keep class * implements org.appdevforall.codeonthego.plugins.api.extensions.EditorExtension { *; }
-keep class * implements org.appdevforall.codeonthego.plugins.api.extensions.ProjectExtension { *; }

# Keep Fragment classes
-keep class * extends androidx.fragment.app.Fragment { *; }