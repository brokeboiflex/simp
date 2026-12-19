# Keep app_process entry point and Shizuku UserService constructors.
-keep class com.anytech.simp.privileged.SimpBrokerMain {
    public static void main(java.lang.String[]);
}
-keep class com.anytech.simp.privileged.PrivilegedBroker {
    public <init>(android.content.Context);
}
-keep class com.anytech.simp.privileged.AudioBroker {
    public <init>(android.content.Context);
}
