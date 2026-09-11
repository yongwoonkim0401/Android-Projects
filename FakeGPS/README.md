# Fake GPS (모의 위치 앱)

지도를 탭하거나 드래그해서 안드로이드 기기에 가짜 GPS 신호를 주입하는 앱입니다.
Google Maps API 키가 필요 없는 OpenStreetMap(osmdroid)을 사용합니다.

> ⚠️ 이 앱은 앱 개발/테스트, 위치 기반 기능 디버깅용입니다. 안드로이드가 개발자
> 옵션의 **"모의 위치 앱 선택"** 으로 공식 지원하는 기능이며, 그 지정 없이는
> 동작하지 않습니다.

## 사용법

1. **빌드 & 설치** (아래 참고)
2. 앱 실행 후 위치 권한 허용
3. **개발자 옵션 활성화**
   - 설정 > 휴대전화 정보 > 빌드 번호 7회 탭
4. **모의 위치 앱 지정**
   - 설정 > 개발자 옵션 > "모의 위치 앱 선택" > **Fake GPS** 선택
5. 앱 실행 시 **실제 현재 위치**로 지도가 자동 이동합니다.
   - 위치 **권한 허용** + 기기의 **위치 서비스(GPS) ON** 상태여야 합니다. 꺼져 있으면 안내
     Toast와 함께 위치 설정 화면이 열립니다.
   - 현재 위치는 우선 **Fused Location(Google Play 서비스)** 으로 실제 fix를 받아오고,
     실패 시 LocationManager(GPS/네트워크)로 폴백합니다. 실내에서도 Wi-Fi/셀 기반으로 대개 잡힙니다.
6. 화면 구성 (전체 화면 지도):
   - 화면 **중앙의 빨간 십자선**이 항상 현재 가짜 위치입니다.
   - 십자선 **바로 아래 첫 번째 줄**에 버튼 3개가 있습니다.
     **Drag 와 Auto 는 서로 독립된 모드**이며, 둘 중 하나라도 ON 이면 모의 위치가 주입되고
     둘 다 OFF 가 되면 **실제(Original) 위치로 되돌아옵니다.**
     - **Drag ON/OFF** (왼쪽, 켜지면 초록색) — 지도를 드래그해 위치를 옮기는 모드
     - **Auto ON/OFF** (가운데, 켜지면 파란색) — 지정한 경로를 따라 자동 이동
     - **오른쪽 아이콘 버튼** — 현재 실제 위치로 되돌아가기
   - **두 번째 줄**에 자동 이동 설정이 있습니다.
     - **"경로 지정"** — 누른 뒤 지도를 탭할 때마다 그 지점이 경로에 **차례로 추가**됩니다.
       첫 탭이 출발점이고, **Auto ON 을 누를 때까지** 찍은 모든 지점을 순서대로 경유합니다.
       (출발=초록 마커, 마지막=빨강 마커, 중간 경유지=파란 마커, 도로 경로는 파란 선으로 표시)
       탭할 때마다 전체 경유지를 지나는 경로를 다시 계산해 미리보기 선이 갱신됩니다.
     - **"경로 취소"** — 가장 마지막에 찍은 지점을 하나씩 취소합니다. 취소 후에는 다시 탭해서
       이어 찍을 수 있고, 남은 지점이 2개 이상이면 경로가 자동으로 다시 계산됩니다.
       (자동 이동 중에는 경로를 바꿀 수 없으니 Auto OFF 후 사용하세요.)
     - **− / + 버튼** — 이동 속도를 **1km/h 단위**로 조정합니다 (1~200km/h, 기본 20km/h).
       자동 이동 중에도 누르는 즉시 현재 위치에서 속도가 바뀝니다.
   - **Drag ON 상태에서 지도를 터치 드래그** → 지도가 움직이면서 십자선(중앙) 아래 좌표로 가짜
     GPS가 **드래그 방향으로 실시간 이동**합니다. 손을 떼면 그 자리에 고정됩니다.
   - **Auto ON 중에는 드래그해도 자동 이동이 멈추지 않습니다.** 경로가 위치를 계속 주도하며,
     손가락은 지도만 둘러봅니다(손을 떼면 다시 이동 지점을 따라갑니다).
   - **Auto 도착 시**: Drag 가 ON 이면 도착 지점에 그대로 고정되고, OFF 면 두 모드가 모두
     꺼진 상태이므로 실제 GPS 로 복귀합니다.
   - **확대/축소**: 두 손가락 핀치 또는 우측 하단 **+/− 버튼**. 최대 21단계까지 확대되어
     세밀하게 위치를 맞출 수 있습니다.
7. **백그라운드 유지**: 위치를 설정하면 **포그라운드 서비스**가 실행되어(알림 표시),
   지도/내비 등 **다른 앱으로 전환해도 모의 위치가 계속 유지**됩니다. 알림의 **"중지"** 를
   누르면 주입을 멈춥니다. (이 기능이 없으면 앱을 벗어난 직후 실제 GPS로 되돌아갑니다.)

## 빌드

### Android Studio (권장)
1. Android Studio에서 `FakeGPS` 폴더 열기
2. Gradle 동기화가 자동으로 실행되며 Gradle 8.9와 wrapper를 내려받습니다
3. 기기/에뮬레이터 연결 후 Run

### 명령줄
Gradle wrapper(`gradlew`)는 Android Studio가 최초 동기화 시 생성합니다.
이미 wrapper가 있다면:
```
./gradlew assembleDebug
```
APK 위치: `app/build/outputs/apk/debug/app-debug.apk`

### 릴리스 APK (서명)
1. `keystore.properties.example` 을 같은 폴더에 `keystore.properties` 로 복사
2. 본인 키스토어 경로/별칭/비밀번호를 채웁니다 (`storeFile` 은 **절대 경로** 권장)
3. `./gradlew assembleRelease` → `app/build/outputs/apk/release/app-release.apk`

`keystore.properties` 는 `.gitignore` 에 등록되어 있어 커밋되지 않습니다.
파일이 없으면 릴리스 빌드는 실패하지 않고 **서명되지 않은 APK** 로 나옵니다.

> Android Studio 의 *Generate Signed Bundle / APK* 마법사를 쓸 경우, 키스토어 경로를
> 파일 이름만 적으면 Gradle 데몬 폴더 기준 상대 경로로 해석되어
> `Keystore file ... not found for signing config 'externalOverride'` 오류가 납니다.
> 반드시 **절대 경로**로 지정하세요.

## 주요 파일
- `app/src/main/java/com/example/fakegps/MainActivity.kt` — 지도, 터치 처리, 현재 위치, UI
- `app/src/main/java/com/example/fakegps/MockLocationService.kt` — 포그라운드 서비스, 모의 위치 주입
- `app/src/main/AndroidManifest.xml` — 권한 (`ACCESS_MOCK_LOCATION`, 포그라운드 서비스 포함)
- `app/src/main/res/layout/activity_main.xml` — UI

## 동작 원리
포그라운드 서비스(`MockLocationService`)가 `LocationManager.addTestProvider()` 로
GPS/NETWORK 테스트 프로바이더를 등록하고 `setTestProviderLocation()` 으로 가짜 위치를,
그리고 `FusedLocationProviderClient.setMockMode()/setMockLocation()` 으로 **Fused Provider**
(대부분의 앱이 사용)까지 함께 주입합니다. 서비스가 250ms 마다 갱신하므로 **다른 앱으로 전환해도**
실제 GPS로 덮어써지지 않고 유지됩니다.
- **드래그 중**: `MapListener.onScroll` 에서 지도 중심(`mapCenter`, 화면 중앙 십자선)을
  읽어 주입합니다. 직전 중심과의 거리·경과 시간으로 실제 속도(m/s)와 방위(bearing)를
  계산해 함께 실어 보냅니다. 사용자 조작인지 구분하기 위해 터치 상태를 별도 오버레이로
  추적하며(제스처는 소비하지 않아 지도는 정상적으로 팬/줌됨), 프로그램에 의한 이동은 무시합니다.
- **시작 위치**: 실행 시 `getLastKnownLocation` + 단발성 위치 업데이트로 실제 현재 위치에
  지도를 중심 이동합니다(모의 프로바이더 등록 전에 실제 위치를 읽음).
- **정지/고정**: 매 틱(250ms)마다 같은 좌표를 재전송해 fix 가 만료되지 않게 유지합니다.
- **자동 이동(도로 경로)**: 경로 지정에서 찍은 **모든 지점을 순서대로 경유**하는 도로 경로를
  **OSRM 공개 서버**(API 키 불필요)에 요청해 GeoJSON 좌표열을 받아옵니다.
  `MockLocationService.updateRoute()` 가 그 좌표열을 받아 매 틱마다 `속도 × 틱 간격` 만큼
  경로를 따라 전진하며(중간 좌표를 넘어가면 다음 구간으로 이어짐), 방위도 진행 중인 구간에
  맞춰 갱신합니다. 경로를 받지 못하면 찍은 지점들을 직선으로 잇는 이동으로 대체되고
  실패 사유가 토스트로 표시됩니다.
  - 서버는 `routing.openstreetmap.de` → `router.project-osrm.org` 순으로 시도합니다.
  - 경로 계산이 끝나기 전에는 자동 이동 ON 이 막힙니다(직선으로 시작되는 것을 방지).
  - 같은 경로가 다시 전달되면 처음으로 되감지 않고 **진행 위치를 유지**한 채 속도만 반영합니다
    (이동 중 속도 조절, 화면 복귀 시 재바인딩에 필요).
- **지도 추종**: osmdroid 의 `animateTo` 는 매 호출마다 감속·가속(ease-in/out)이라 틱마다
  멈칫거립니다. 그래서 `LinearInterpolator` 로 다음 갱신 시점까지 **등속으로** 직접 팬 하여
  끊김 없이 따라갑니다. 손가락이 지도에 닿아 있는 동안에는 따라가지 않습니다.
