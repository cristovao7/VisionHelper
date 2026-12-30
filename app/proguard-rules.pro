# VisionHelper - regles de reduction de code (ProGuard / R8)
# minifyEnabled est desactive dans buildTypes/release, ces regles
# s'appliquent seulement si l'active manuellement.

-keep class com.visionhelper.** { *; }
-keep class org.tensorflow.lite.** { *; }
-dontwarn org.tensorflow.lite.**
