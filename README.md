# Android Projects

개인용 Android 앱 모음. 각 폴더가 독립된 Gradle 프로젝트입니다.

| 프로젝트 | 설명 |
|---|---|
| [AndroidCCTV](AndroidCCTV) | 구형 폰을 CCTV로 — 자체 구현 HTTP 서버로 H.264/MJPEG 실시간 스트리밍 + 웹 제어 패널, 시청자 없으면 인코더까지 완전히 끄는 절전 대기 상태, 보는 쪽 마이크로 CCTV 폰에 말하기 |
| [BigSpaceKeyboard](BigSpaceKeyboard) | 스페이스바를 더 넓고 더 높게 만든 키보드(IME). 키 배치/터치/렌더링 직접 구현, 멀티터치로 빠르게 쳐도 안 밀림, Shift·백스페이스를 스페이스바 양옆 윗단에 배치(줄 높이 조절 가능), 모음 8개로 줄이고 연타로 채운 한글 두벌식, 길게 눌러 쓰는 기호 39종, 기호 팔레트 553자와 이모지 팔레트 1,106자(카테고리별 스크롤), 자판 맨 윗줄에 이모지·클립보드·설정 버튼, 문자로 온 인증번호를 그 줄에 바로 띄워 한 번에 입력, 스페이스바 드래그로 커서 이동 |
| [CamRuler](CamRuler) | 그린에서 퍼팅 라인을 읽는 앱(갤럭시 S23 울트라 기준). 공/중간/홀 옆 최대 세 지점의 경사를 중력 센서로 재고, 카메라 높이+내림각(중력 센서 직접 계산)으로 홀까지 거리를 잰 뒤, 공의 구름 운동을 적분해 조준점과 세기를 알려준다 (거리 센서·인터넷 불필요) |
| [FakeGPS](FakeGPS) | osmdroid 기반 모의 위치(Mock GPS) 주입 앱. 지도 탭/드래그로 위치 이동, 경유지를 여러 곳 찍으면 OSRM 도로 경로를 순서대로 따라 지정 속도(1~200km/h)로 자동 이동, 드래그와 자동 이동을 동시에 켤 수 있음 (Google Maps API 키 불필요) |
| [GpsToggleWidget](GpsToggleWidget) | 홈 화면 위젯으로 GPS 위치 로그 수집 on/off + GPX 경로/그래프 뷰어 |
| [PeakFinder](PeakFinder) | 후면 카메라 영상 위에 그 방향 산봉우리의 이름·높이·거리를 겹쳐 표시. 전국 봉우리 17,473곳(정상 좌표+고도) 표를 내장, 없는 곳은 카카오/네이버 장소 검색 + 2단계 DEM 탐색으로 보완, 앞 능선에 가려진 봉우리는 지형 단면으로 걸러 흐리게 표시, 봉우리/태양을 짚어 지자기 오차를 정확히 보정, 두 손가락 확대 |
| [SangilWidget](SangilWidget) | 홈 화면 위젯 탭으로 "산길샘" 앱의 시작/종료 버튼을 AccessibilityService로 자동 클릭 |
| [SciCalc](SciCalc) | 갭 버퍼 + 스택 기반 파싱으로 긴 수식도 힙 할당 없이 처리하는 공학용 계산기 |
| [SteadyPlayer](SteadyPlayer) | 폰이 바빠도 안 끊기는 음악 플레이어 + 간단한 동영상 플레이어. 폴더별 선곡(폴더 단위 재생 목록·셔플), 곡 파일 전체(현재+다음 곡)를 RAM에 올려 재생, 최대 10분 앞서 읽는 미리 할당 버퍼, 1~2초 PCM 출력 버퍼, 오디오 우선순위 재생 스레드, 버퍼 상태 실시간 표시 (Media3 ExoPlayer) |
| [WeightTracker](WeightTracker) | 캘린더 기반 체중 기록 + 기간별 그래프, Room DB, CSV 가져오기/내보내기 |

각 프로젝트의 상세 내용(설치, 사용법, 구조)은 폴더 안의 README를 참고하세요.

## 공통 개발 환경

- Kotlin, Gradle (각 프로젝트에 wrapper 포함)
- Android Studio로 각 폴더를 개별 프로젝트로 열어서 빌드/실행
- 명령줄 빌드 예시:
  ```bash
  cd <프로젝트 폴더>
  ./gradlew assembleDebug
  ```

## 주의

- `GpsToggleWidget/app/src/main/java/com/example/gpstogglewidget/MapKeys.kt`와 `PeakFinder/app/src/main/java/com/example/peakfinder/MapKeys.kt`에 네이버/카카오 지도 API 키가 평문으로 들어있습니다(PeakFinder는 GpsToggleWidget의 키를 그대로 재사용). 저장소가 비공개(private)가 아니라면 반드시 제거하거나 로컬 설정으로 분리하세요.
- 각 프로젝트의 `local.properties`, 키스토어(`*.jks`/`*.keystore`), 빌드 산출물(`build/`, `.gradle/`)은 `.gitignore`로 제외되어 있습니다.
