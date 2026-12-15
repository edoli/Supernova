# The Kotlin test APK is shrunk separately. Its calls are invisible to the app shrinker.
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
