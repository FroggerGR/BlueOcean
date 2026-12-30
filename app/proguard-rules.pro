# Keep manifest-declared components and WorkManager workers
-keep class com.blueocean.ai.BlueOceanApp { *; }
-keep class com.blueocean.ai.MainActivity { *; }
-keep class * extends androidx.lifecycle.AndroidViewModel {
    public <init>(android.app.Application);
}
-keep class * extends androidx.lifecycle.ViewModel {
    public <init>(...);
}
-keep class com.blueocean.ai.agent.SwarmBackgroundWorker { *; }
-keep class com.blueocean.ai.voice.BlueOceanVoiceCallService { *; }
-keep class com.blueocean.ai.update.UpdateInstallReceiver { *; }
-keep class com.blueocean.ai.update.PackageReplacedReceiver { *; }

# Keep Android 15 Default Digital Assistant & Screen Interaction Services
-keep class com.blueocean.ai.assistant.BlueOceanVoiceInteractionService { *; }
-keep class com.blueocean.ai.assistant.BlueOceanSessionService { *; }
-keep class com.blueocean.ai.assistant.BlueOceanRecognitionService { *; }
-keep class com.blueocean.ai.assistant.BlueOceanAccessibilityService { *; }
-keep class com.blueocean.ai.assistant.AssistProxyActivity { *; }
-keep class com.blueocean.ai.assistant.CircleToSearchOverlayView { *; }
-keep public class * extends android.service.voice.VoiceInteractionService { public <init>(); }
-keep public class * extends android.service.voice.VoiceInteractionSessionService { public <init>(); }
-keep public class * extends android.speech.RecognitionService { public <init>(); }
-keep public class * extends android.accessibilityservice.AccessibilityService { public <init>(); }

# Keep JNI native bridge and TokenCallback methods invoked directly from C++ (GetMethodID)
-keep class com.blueocean.ai.engine.NativeLlamaBridge { *; }
-keep class com.blueocean.ai.engine.NativeLlamaBridge$* { *; }
-keep class com.blueocean.ai.engine.TokenCallback { *; }
-keep class * implements com.blueocean.ai.engine.TokenCallback {
    public void onTokenBytes(byte[]);
}
-keepclasseswithmembernames class * {
    native <methods>;
}

# Keep Sherpa-ONNX JNI classes (critical for on-device Kokoro-82M neural TTS)
-keep class com.k2fsa.sherpa.onnx.** { *; }
-dontwarn com.k2fsa.sherpa.onnx.**

-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.json.**

