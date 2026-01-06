# UnifiedSensorBridge2 2025-12-12

```
██╗   ██╗███╗   ██╗██╗███████╗██╗███████╗██████╗ 
██║   ██║████╗  ██║██║██╔════╝██║██╔════╝██╔══██╗
██║   ██║██╔██╗ ██║██║█████╗  ██║█████╗  ██║  ██║
██║   ██║██║╚██╗██║██║██╔══╝  ██║██╔══╝  ██║  ██║
╚██████╔╝██║ ╚████║██║██║     ██║███████╗██████╔╝
 ╚═════╝ ╚═╝  ╚═══╝╚═╝╚═╝     ╚═╝╚══════╝╚═════╝ 
```

Unity(Quest 포함)에서 Android BLE 센서 데이터를 받아 CSV로 기록하기 위한 Android Library(AAR) + Unity-side 스크립트 묶음입니다.

이 저장소의 README는 재배포/공유를 고려해 MAC/UUID 같은 민감 식별 정보를 의도적으로 포함하지 않습니다.

## What you get

- Android AAR(`app-release.aar`)로 제공되는 Java 브리지
    - `UnifiedSensorBridge`: Unity가 호출하는 단일 진입점
    - `PolarBridge`: 표준 BLE Heart Rate Notification 기반 HR/RR 수신
    - `Shimmer3Bridge`: Shimmer 연결/데이터 파이프라인(현재는 완성도에 제한이 있을 수 있음)
- Unity 스크립트(`02_Scripts/`) 예제
    - 센서 커넥터 및 통합 로깅(시간 기반 기록)

## Repository layout

```
UnifiedSensorBridge2/
├── app/                              # Android library module (AAR)
│   ├── src/main/AndroidManifest.xml   # BLE 권한/feature 선언 (라이브러리용)
│   ├── src/main/java/com/impact/unifiedsensorbridge/
│   │   ├── UnifiedSensorBridge.java   # Unity에서 호출하는 통합 브리지
│   │   ├── PolarBridge.java           # BLE HR notify 수신/파싱
│   │   └── Shimmer3Bridge.java        # Shimmer 연결/데이터 처리
│   └── build.gradle                   # Android build 설정
├── 02_Scripts/                       # Unity C# scripts (샘플)
│   ├── Core/
│   │   ├── MultiSensorManager.cs      # 기록/버퍼링/통합 레코드 생성 (시간 기반)
│   │   ├── CSVLogger.cs               # CSV 저장
│   │   └── DataStructures.cs          # 샘플/레코드 구조체
│   └── Sensors/
│       ├── UnifiedSensorBridge.cs     # Unity↔Android 브리지 래퍼
│       ├── PolarConnector.cs          # Polar 데이터 수신/상태
│       └── Shimmer3Connector.cs       # Shimmer 데이터 수신/상태
├── UnifiedSensorBridge_Patched.aar    # 최근 빌드 산출물(이름만 유지)
├── UnifiedSensorBridge_HRNotify.aar   # 최근 빌드 산출물(이름만 유지)
└── build.gradle / settings.gradle     # Gradle 루트
```

## Data flow (end-to-end)

1) Unity에서 `UnifiedSensorBridge`(C#)가 Android Java 클래스(`com.impact.unifiedsensorbridge.UnifiedSensorBridge`)를 생성합니다.

2) Unity가 Android Activity를 전달하여 `initialize(activity)` 호출
     - BLE/GATT는 Android Context가 필요합니다.

3) Unity가 `connect...()`를 호출
     - Polar는 표준 Heart Rate notify를 enable 하고, notify payload에서 HR/RR을 파싱합니다.

4) Unity가 주기적으로 `getDataAsJSON()`을 호출하여 최신값을 가져옵니다.

5) `MultiSensorManager`가 기록을 수행
     - 이전: 프레임 기반(60프레임마다 기록)
     - 현재: 시간 기반(`recordIntervalSeconds`, 기본 0.05s)

## Raw-only policy (important)

이 프로젝트에서 **raw**는 다음을 의미합니다.

- **raw = `BluetoothGattCallback`에서 들어온 `byte[]` payload 복사본 그대로**
- **callback 1회 = CSV 1줄** (framing/재조립/파싱 금지)
- 예외: **Polar Heart Rate Measurement(0x2A37)** 는 `heartRate`, `rrInterval`만 기록/파싱 허용

즉, Shimmer는 앱 내부에서 값으로 “가공”하지 않고, 오프라인에서 `rawBase64`를 기반으로 후처리하는 것을 전제로 합니다.

## Recording on Android (RawCsvLogger)

Unity polling 드랍을 피하기 위해, Android 쪽에서 **notify payload를 즉시 CSV로 누적 기록**할 수 있습니다.

- 저장 위치: 앱 전용 외부 저장소 `.../Android/data/<package>/files/Logs/`
     - 예: `com.impact.appbuild` 디버그 앱은 `/sdcard/Android/data/com.impact.appbuild/files/Logs/`
- 파일은 2개로 분리 생성
     - `*_polar_raw_ble_YYYYMMDD_HHMMSS.csv`
     - `*_shimmer_raw_ble_YYYYMMDD_HHMMSS.csv`

### CSV schema

- Polar CSV (11 columns)
     - `unixTimeMs,sensorType,deviceAddress,packetCounter,hrSource,rawLen,rawBase64,heartRate,rrInterval,serviceUuid,charUuid`
- Shimmer CSV (8 columns, HR columns 없음)
     - `unixTimeMs,sensorType,deviceAddress,packetCounter,rawLen,rawBase64,serviceUuid,charUuid`

## Demo APK (appbuild)

Unity 연동과 별개로, 실제 기기에서 BLE 연결/Raw CSV 로깅을 빠르게 검증하기 위한 데모 앱 모듈이 포함되어 있습니다.

- 모듈: `:appbuild`
- 패키지 예시: `com.impact.appbuild`

### Build

```powershell
Set-Location -Path "C:\Users\Impact\appbuild"
./gradlew.bat :appbuild:assembleDebug
```

### Install / run (ADB)

```powershell
adb devices -l
adb install -r appbuild\build\outputs\apk\debug\appbuild-debug.apk
adb shell am force-stop com.impact.appbuild
adb shell am start -n com.impact.appbuild/.MainActivity
```

### Pull logs

```powershell
adb shell "ls -t /sdcard/Android/data/com.impact.appbuild/files/Logs | head"
adb pull /sdcard/Android/data/com.impact.appbuild/files/Logs ./pulled_from_phone/Logs
```

## Build (Android AAR)

PowerShell:

```powershell
Set-Location -Path "C:\Users\Impact\AndroidStudioProjects\UnifiedSensorBridge2"
.gradlew.bat clean assembleRelease
```

결과물:

- `app\build\outputs\aar\app-release.aar`

## Use in Unity

1) AAR 배치

- `app\build\outputs\aar\app-release.aar`를 Unity 프로젝트의 `Assets/Plugins/Android/`로 복사

2) 런타임 권한

- Android 12+에서는 `BLUETOOTH_SCAN`, `BLUETOOTH_CONNECT` 권한 런타임 승인 필요
- 본 AAR은 `AndroidManifest.xml`에 권한 선언을 포함하지만, 실제 런타임 승인 로직은 Unity/앱 레벨에서 처리해야 합니다.

3) C#에서 호출 예시(식별자는 플레이스홀더 사용)

```csharp
using UnityEngine;

var unityPlayer = new AndroidJavaClass("com.unity3d.player.UnityPlayer");
var activity = unityPlayer.GetStatic<AndroidJavaObject>("currentActivity");

var bridge = new AndroidJavaObject("com.impact.unifiedsensorbridge.UnifiedSensorBridge");
bridge.Call("initialize", activity);

// 예: 디바이스 주소는 직접 입력/설정 UI/인스펙터로 주입
string polarAddress = "<POLAR_DEVICE_ADDRESS>";
string shimmerAddress = "<SHIMMER_DEVICE_ADDRESS>";

// 프로젝트의 Java API에 맞는 메서드로 호출
bridge.Call("connectAllSensors");

string json = bridge.Call<string>("getDataAsJSON");
Debug.Log(json);
```

## JSON contract

`UnifiedSensorBridge.getDataAsJSON()`은 다음 키들을 포함하도록 구성되어 있습니다(일부 센서/필드는 미구현 또는 0일 수 있음).

- Polar 관련: `heartRate`, `rrInterval`, `ppInterval`, `heartRateVariability`, `polarConnected`
- Shimmer 관련: `gsrRaw`, `gsrResistance`, `gsrConductance`, `ppgRaw`, `accelX/Y/Z`, `gyroX/Y/Z`, `shimmerConnected`
- 공통: `timestamp`

Unity의 `CompleteSensorData` 구조체 키와 일치하도록 유지하는 것을 목표로 합니다.

## Recording (CSV)

`02_Scripts/Core/MultiSensorManager.cs`가 통합 레코드를 생성하고 `CSVLogger`가 저장합니다.

- `recordIntervalSeconds`: 기록 주기(초). Quest FPS에 영향을 받지 않도록 시간 기반으로 동작합니다.
- `bufferDuration`: 보간/최근값 참조를 위한 버퍼 길이
- `useInterpolation`: 버퍼를 기반으로 간단 보간(옵션)

## Troubleshooting

### HR이 계속 0으로 나오는 경우

- Polar가 실제로 Heart Rate notify를 송신 중인지 확인
- Android 권한(특히 `BLUETOOTH_CONNECT`)이 승인되었는지 확인
- Unity에서 `initialize(activity)`를 호출했는지 확인(컨텍스트 없으면 GATT 연결 실패)

### Quest에서 CSV가 듬성듬성 찍히는 문제

- 프레임 기반 기록은 FPS 저하 시 기록 간격이 커집니다.
- 본 프로젝트는 기본 기록 방식을 시간 기반으로 바꿨으니 `recordIntervalSeconds`를 확인하세요.

### Shimmer 값이 0인 경우

- Shimmer는 단순 GATT read가 아니라 스트리밍/프로토콜 처리 단계가 추가로 필요할 수 있습니다.
- 현재 코드의 Shimmer 파이프라인은 환경/펌웨어/프로파일에 따라 추가 구현이 필요할 수 있습니다.

## Build / runtime requirements

- Gradle: 8.x
- Android: `compileSdk 34`, `targetSdk 34`, `minSdk 29`
- Java: 8
- Unity: 2022.3+
- Device: ARM64(Quest 계열 포함)
Recent changes
---
2025-12-15
Unity CSV의 polarDataValid/shimmerDataValid를 “버퍼가 있으면 무조건 true”에서 “최근 업데이트 + 실제 신호(비0) 존재” 조건으로 강화
Unity Android 빌드(dex/D8)에서 발생하던 익명 내부 클래스 기반 NPE를 피하기 위해 BLE BluetoothGattCallback을 named callback 클래스로 분리
Polar: PolarGattCallback 도입
Shimmer: ShimmerGattCallback 도입
Shimmer3 쪽 BLE GATT 최소 파이프라인(서비스 discover → notify enable(CCCD) → start streaming write) 흐름을 추가하고, 수신 여부를 카운터/타임스탬프로 확인 가능하도록 보강
2026-01-04
- Shimmer3Bridge: 데이터 채널 게이팅 강화
     - ACK(65333333-a115-11e2-9e9a-0800200ca101)은 프레임 재조립/디코드 대상으로 제외하고
          UNACK(65333333-a115-11e2-9e9a-0800200ca102)만을 센서 데이터 스트림으로 처리합니다.

- Shimmer3Bridge: 휴리스틱 제거 및 가용성 표기
     - 확인되지 않은 `intAdc`/`extAdc` 자동 매핑을 제거했습니다(더 이상 임의 매핑으로 값 채우지 않음).
     - 디코드 가용성 플래그(`gsrRawAvailable`, `ppgRawAvailable`, `intAdcAvailable`, `extAdcAvailable`, `accelAvailable`, `gyroAvailable`)를 추가하여
          UI/후처리에서 0값을 실제 값으로 오해하지 않도록 했습니다.
     - 최근 디코드의 신선도 기준(약 2초)을 도입하여 오래된 디코드 결과가 표시되지 않도록 했습니다.

- JSON/로그: 진단 필드 추가
     - `lastDecodedCharUuid`를 JSON에 포함시켜 어떤 특성(UUID)에서 디코드가 발생했는지 파악 가능하게 했습니다.

- Unity side: 파싱 경로 점검
     - Unity는 Android의 JSON을 파싱하여 기존 동작을 유지합니다. 그러나 `...Available` 플래그를 확인하도록 방어 로직 추가가 필요합니다(추가 패치 권장).

Notes:
- 변경 파일: `app/src/main/java/com/impact/unifiedsensorbridge/Shimmer3Bridge.java`
- 목표: 원시(raw) 증거 로그는 그대로 유지하면서, 디코드/표현에서의 "호도"(heuristic/placeholder)가 남지 않도록 정직성 강화

2026-01-06
- RawCsvLogger: Polar/Shimmer 로그를 **파일 2개로 분리**하고, Shimmer CSV에서 `hrSource/heartRate/rrInterval` 컬럼 제거
- Shimmer3Bridge: **raw-only** 정의에 맞춰 notify payload를 그대로 복사(Base64)하여 `callback 1회 = CSV 1줄`로 기록
- UnifiedSensorBridge: JSON에 `shimmerPacketCounter`, `shimmerRawLen`, `shimmerRawBase64`를 포함하여 raw 가시성 강화
- appbuild 데모 앱: CSV start/stop 및 경로/라인수/에러 표시로 실기기 검증 루프 개선
