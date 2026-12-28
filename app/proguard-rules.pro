# Keep Android application, activity, and Compose ViewModels
-keep class com.blueocean.ai.BlueOceanApp { *; }
-keep class com.blueocean.ai.MainActivity { *; }
-keep class com.blueocean.ai.ui.BlueOceanViewModel { *; }
-keep class * extends androidx.lifecycle.AndroidViewModel {
    public <init>(android.app.Application);
}
-keep class * extends androidx.lifecycle.ViewModel {
    public <init>(...);
}
-keep class com.blueocean.ai.agent.SwarmBackgroundWorker { *; }

# Keep Android 15 Default Digital Assistant & Screen Interaction Services
-keep class com.blueocean.ai.assistant.BlueOceanVoiceInteractionService { *; }
-keep class com.blueocean.ai.assistant.BlueOceanSessionService { *; }
-keep class com.blueocean.ai.assistant.BlueOceanRecognitionService { *; }
-keep class com.blueocean.ai.assistant.BlueOceanAccessibilityService { *; }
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

# BlueOcean Voice, Barge-In, and Live Project Steering classes
-keep class com.blueocean.ai.agent.ProjectSteeringIntent** { *; }
-keep class com.blueocean.ai.ui.ActiveProjectState { *; }
-keep class com.blueocean.ai.ui.ProjectPhase { *; }
-keep class com.blueocean.ai.voice.VoiceEngine { *; }
-keep class com.blueocean.ai.voice.FemaleVoiceSelector** { *; }
-keep class com.blueocean.ai.voice.BargeInVadDetector { *; }
-keep class com.blueocean.ai.voice.VoiceCallPhase { *; }
-keep class com.blueocean.ai.voice.FemaleVoicePreset** { *; }
-keep class com.blueocean.ai.voice.FemaleVoicePresets** { *; }
-keep class com.blueocean.ai.voice.BlueOceanVoiceCallService { *; }
-keep class com.blueocean.ai.voice.KokoroModelInstaller** { *; }
-keep class com.blueocean.ai.voice.KokoroOfflineTtsClient** { *; }
-keep class com.blueocean.ai.engine.VoiceResponseSanitizer { *; }

# v2.0.0 Private GitHub Auto-Updater & BroadcastReceivers
-keep class com.blueocean.ai.update.** { *; }
