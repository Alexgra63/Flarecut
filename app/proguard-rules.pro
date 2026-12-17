-dontwarn java.awt.**
-keep class androidx.profileinstaller.** { *; }
-dontwarn androidx.profileinstaller.**

# Strip all android.util.Log calls in release builds
-assumenosideeffects class android.util.Log {
    public static boolean isLoggable(java.lang.String, int);
    public static int v(...);
    public static int i(...);
    public static int d(...);
    public static int w(...);
    public static int e(...);
    public static int wtf(...);
}
