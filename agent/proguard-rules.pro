-keep class eu.darken.porter.privileged.PorterServer { public static void main(java.lang.String[]); }
-keep class eu.darken.porter.manager.adb.PairingContext { *; }
-keep class com.supernova.agent.SessionProvider { public static *** connectedSession(); }
-keep interface com.supernova.agent.IPorterSession { *; }
-keep class eu.darken.porter.manager.adb.AdbKey { public <init>(...); }
-keep class eu.darken.porter.manager.adb.PreferenceAdbKeyStore { public <init>(...); }
-keep class eu.darken.porter.manager.adb.AdbPairingClient { public <init>(...); public boolean start(); public void close(); }
-keep class org.conscrypt.** { *; }
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.jsse.**
# WebRTC uses JNI callbacks, including Java methods looked up by name.
-keep class org.webrtc.** { *; }
# libjingle also loads JniZero by name during JNI_OnLoad, before the first connection.
-keepclasseswithmembers class org.jni_zero.** {
    @org.jni_zero.CalledByNative <methods>;
}
