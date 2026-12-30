# VisionHelper - regles de reduction de code (ProGuard / R8)
# minifyEnabled est desactive dans buildTypes/release ; ces regles
# s'appliquent si la reduction est activee manuellement.

-keep class com.visionhelper.** { *; }
-keep class org.tensorflow.lite.** { *; }
-keep class org.tensorflow.lite.gpu.** { *; }
-dontwarn org.tensorflow.lite.**
