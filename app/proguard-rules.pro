# R8 full mode tuning: keep only what Android needs to instantiate by name.
-keepclassmembers class * extends android.view.View {
    public <init>(android.content.Context);
    public <init>(android.content.Context, android.util.AttributeSet);
}
-keepclassmembers class * extends android.app.Activity {
    protected void onCreate(android.os.Bundle);
}
# Service 由系统按类名实例化：只须留下无参构造。生命周期方法都是 override，
# R8 会自动保留，不必用 { *; } 把整个类钉住（那样成员无法裁剪和混淆）。
-keepclassmembers class * extends android.app.Service { public <init>(); }

# org.json 是 Android framework 自带的类，不在 APK 里，无需 keep。

# JNI 静态绑定按类名/方法名查找：统一保留所有 native 方法及其所属类名，
# 比逐个整类 keep 更窄，也不会漏掉 BuiltinDecoder 这类后加的 native 入口。
-keepclasseswithmembernames class * {
    native <methods>;
}
