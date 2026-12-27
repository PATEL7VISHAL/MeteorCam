# Keep rules for the camera and session modules go here if R8 strips something needed.

# kotlinx.serialization needs the generated serializers in a minified release build.
-keepattributes *Annotation*, InnerClasses, Signature, EnclosingMethod
-dontnote kotlinx.serialization.**
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.meteorcam.**$$serializer { *; }
-keepclassmembers class com.meteorcam.** {
    *** Companion;
}
-keepclasseswithmembers class com.meteorcam.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# R8 9.5 merged CameraScreen lambdas into unrelated classes and produced a
# VerifyError on launch. Keep those Compose methods in their own class.
-keep class com.meteorcam.app.ui.camera.CameraScreenKt { *; }
-keep class com.meteorcam.app.ui.camera.CameraScreenKt$* { *; }
