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
