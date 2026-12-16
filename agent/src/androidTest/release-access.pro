# The Kotlin test APK is shrunk separately. Its calls are invisible to the app shrinker.
-keep class com.supernova.agent.AutomationLoop { *; }
-keep class com.supernova.agent.RunOptions { *; }
-keep class com.supernova.agent.RunResult { *; }
-keep class com.supernova.agent.EndReason { *; }
-keep class com.supernova.agent.DisplayStep { *; }
-keep class com.supernova.agent.TargetInfo { *; }
-keep interface com.supernova.agent.ScreenDriver { *; }
-keep interface com.supernova.agent.ObservedScreen { *; }
-keepclassmembers class com.supernova.agent.SessionProvider {
    public static final com.supernova.agent.SessionProvider$Companion Companion;
}
-keep class com.supernova.agent.SessionProvider$Companion {
    public com.supernova.agent.IPorterSession connectedSession();
}
# Kotlin use {} closes both Closeable and AutoCloseable resources in the tests.
-keep class kotlin.io.CloseableKt {
    public static void closeFinally(java.io.Closeable, java.lang.Throwable);
}
-keep class kotlin.jdk7.AutoCloseableKt {
    public static void closeFinally(java.lang.AutoCloseable, java.lang.Throwable);
}
-keep class kotlin.ExceptionsKt
-keep class kotlin.ExceptionsKt__ExceptionsKt {
    public static void addSuppressed(java.lang.Throwable, java.lang.Throwable);
}
