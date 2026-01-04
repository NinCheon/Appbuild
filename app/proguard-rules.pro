# Unity와 AAR 플러그인 사용을 위한 ProGuard 규칙

# Unity에서 호출할 메서드들을 난독화에서 제외
-keep class com.impact.unifiedsensorbridge.UnifiedSensorBridge {
    public *;
}

-keep class com.impact.unifiedsensorbridge.PolarBridge {
    public *;
}

-keep class com.impact.unifiedsensorbridge.Shimmer3Bridge {
    public *;
}

-keep class com.impact.unifiedsensorbridge.CSVExporter {
    public *;
}

# Unity 네이티브 호출을 위한 클래스 보존
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

# Gson 직렬화/역직렬화를 위한 클래스 보존
-keep class com.impact.unifiedsensorbridge.UnifiedSensorBridge$IntegratedSensorData {
    *;
}

# Bluetooth 관련 클래스 보존
-keep class android.bluetooth.** { *; }
-keep class androidx.bluetooth.** { *; }

# Polar SDK 관련 클래스 보존 (만약 사용한다면)
-keep class com.polar.sdk.** { *; }
-keep class io.reactivex.rxjava3.** { *; }

# Gson 라이브러리 보존
-keepattributes Signature
-keepattributes *Annotation*
-keep class sun.misc.Unsafe { *; }
-keep class com.google.gson.** { *; }

# VR/Quest 관련 클래스 보존
-keep class com.oculus.** { *; }
-keep class org.khronos.** { *; }

# 네이티브 메서드 보존
-keepclasseswithmembernames class * {
    native <methods>;
}

# 예외 처리를 위한 라인 번호 정보 보존
-keepattributes SourceFile,LineNumberTable

# 로그 관련 최적화 (릴리스 빌드에서 Log.d, Log.v 제거)
-assumenosideeffects class android.util.Log {
    public static boolean isLoggable(java.lang.String, int);
    public static int v(...);
    public static int d(...);
}

# Apache Commons Math 라이브러리 보존
-keep class org.apache.commons.math3.** { *; }
-dontwarn org.apache.commons.math3.**