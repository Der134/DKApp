-keepclasseswithmembernames class * {
    native <methods>;
}

# :core-mt JNI & C++ GetMethodID callback reflection
-keep class com.dkapp.mt.LlamaBridge { *; }
-keep interface com.dkapp.mt.TranslateSink { *; }
-keep class * implements com.dkapp.mt.TranslateSink {
    public void onToken(java.lang.String);
    public void onMetrics(int, int, double, double, double, double, java.lang.String, java.lang.String);
}

# sherpa-onnx & piper-phonemize AAR C++ GetFieldID / FindClass reflection
-keep class com.k2fsa.sherpa.onnx.** { *; }
-keep class com.github.csukuangfj.piper.phonemize.** { *; }

# Bundled ML Kit Latin OCR native pipeline
-keep class com.google.mlkit.** { *; }
-keep @com.google.android.gms.common.annotation.KeepName class * { *; }

# Room entities & DAOs
-keep class com.dkapp.data.db.** { *; }

# P6: System ACTION_PROCESS_TEXT translucent lookup Activity
-keep class com.dkapp.dictionary.ProcessTextLookupActivity { *; }

# P6: Explicit ComponentName handoff target (MainActivity) & offline English TTS callbacks
-keep class com.dkapp.MainActivity { *; }
-keep class com.dkapp.dictionary.OfflineEnglishTtsPlayer$* { *; }

# P6.2 PoC: Zero-screen-reading AccessibilityService for VoIP concurrent capture
-keep class com.dkapp.session.DkVoipAccessibilityService { *; }
