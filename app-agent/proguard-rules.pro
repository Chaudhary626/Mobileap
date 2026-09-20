# Strip all Android Log invocations in release builds to prevent accidental secret leakage
-assumenosideeffects class android.util.Log {
    public static boolean isLoggable(java.lang.String, int);
    public static int v(...);
    public static int d(...);
    public static int i(...);
    public static int w(...);
    public static int e(...);
}

# Keep cryptographic primitives and serialization models
-keep class com.personal.rc.crypto.** { *; }
-keep class com.personal.rc.protocol.model.** { *; }
-keep class com.personal.rc.protocol.frame.** { *; }
-keep class org.bouncycastle.** { *; }
