# Unity AAR 플러그인 사용을 위한 Consumer ProGuard 규칙
# 이 파일은 AAR 라이브러리를 사용하는 앱에 자동으로 적용됩니다.

# Unity에서 호출할 public 메서드들 보존
-keep class com.impact.unifiedsensorbridge.UnifiedSensorBridge {
    public *;
}

# JSON 직렬화를 위한 데이터 클래스 보존
-keep class com.impact.unifiedsensorbridge.UnifiedSensorBridge$IntegratedSensorData {
    *;
}

# Bluetooth 권한 체크 메서드 보존
-keep class androidx.core.app.ActivityCompat {
    public static int checkSelfPermission(android.content.Context, java.lang.String);
}

# Unity 네이티브 호출 보존
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
    public <init>(android.content.Context);
}

# Gson 직렬화 보존
-keepattributes Signature
-keep class com.google.gson.** { *; }