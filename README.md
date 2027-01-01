# HAON-AR HUD — 안드로이드 컴패니언 앱

하온님의 DIY AR 안경 **HAON-AR-v2.1** (`ESP32-C3 SuperMini` + 0.96인치 OLED)을 폰에서 조종하는 네이티브 안드로이드 앱이에요.
GitHub Actions가 `app-debug.apk`를 자동으로 만들어요.

## 1. GitHub Actions로 APK 받기

1. 이 저장소의 **Actions** 탭 → **Build HAON-AR HUD Debug APK** 선택
2. **Run workflow** (또는 `main`에 push만 해도 자동 실행)
3. 초록색 체크가 뜨면 실행 화면 아래 **Artifacts**에서 **`HAON-AR-v2.1-debug-apk`**를 내려받기
4. 압축을 풀면 `app-debug.apk` → 폰으로 옮겨서 설치 (설정에서 "출처를 알 수 없는 앱 설치" 허용)

## 2. 폰에 설치한 다음 (Galaxy)

1. 앱을 열고 **안경 연결하기** → 블루투스 권한 허용 → ESP32-C3 전원 ON
2. `HAON-AR-v2.1`을 자동으로 찾아 연결돼요 (상태칩이 **CONNECTED** 초록색으로 바뀜)
3. **알림 접근 켜기** → 목록에서 **HAON-AR HUD**를 켜기 (알림 자동 전달에 필요)
4. **알림 자동 전송** 스위치 ON

## 3. 앱 기능

| 카드 | 하는 일 |
|---|---|
| 1 · 안경 연결 | BLE 스캔·자동 연결·자동 재연결, 테스트 메시지, 폰 찾기 상태 |
| 2 · 알림 자동 전달 | 다른 앱 알림을 안경으로 전송, 중요 알림 필터, 앱 선택 (Pickle/Kakao/지도/모든 앱) |
| 3 · 길 안내 | `NAV|방향|거리|문구` — U/L/R/UL/UR/UT/ARR 버튼 |
| 4 · 메시지 | `MSG|태그|줄1|줄2` + 프리셋 4개 (SAVE ROBLOX!, LOOK UP!, BATTERY LOW, CALL MOM) |
| 5 · 시계 | 폰 시각·날짜를 `CLK|hh:mm|yyyy-mm-dd|메모`로 전송 |
| 6 · 노트 | **한글 고정 메모** — 128×64 비트맵으로 렌더해서 안경에 고정 표시 (한글 11,172자 전부 OK) |
| 7 · 화면 제어 | MODE (NAV/MSG/CLK/STAT), MIRROR, BRIGHT 1~255 |
| 8 · 마지막 패킷 | 안경으로 실제 보낸 패킷 미리보기 |

### 폰 찾기
안경의 버튼(**GPIO 3**)을 **1.2초 이상 길게** 누르면 안경이 `FIND` 신호를 폰으로 보내요.
그러면 폰이 알람 소리(최대 볼륨, 반복) + 진동 + "찾았어! (소리 끄기)" 알림을 띄워요.

### 한글 표시
- **글자 프로토콜(MSG/NAV/CLK)**: ESP32의 3×5 폰트는 영문 대문자·숫자만 그려요. 앱이 한글 알림을 주요 단어만 영어로 바꿔 보내요 (블럭시→BLOXY, 좌회전→LEFT...).
- **프레임 프로토콜(노트)**: 폰이 128×64 1비트 화면(1024바이트)을 통째로 그려서 BLE로 전송해요. 한글·이모지·굵은 글씨 전부 완벽하게 나와요.

## 4. BLE 프로토콜 (펌웨어 `haon-ar-hud-ble.ino`와 100% 동일)

- Device name: `HAON-AR-v2.1`
- Service UUID: `4fafc201-1fb5-459e-8fcc-c5c9c331914b`
- RX (폰→안경): `beb5483e-36e1-4688-b7f5-ea07361b26a8` (`WRITE | WRITE_NR`)
- TX (안경→폰): `beb5483f-36e1-4688-b7f5-ea07361b26a8` (`NOTIFY | READ`, `"FIND"`)
- 텍스트: UTF-8 120바이트 이하 한 패킷
- 프레임: `[0xFE][0x55][0x01][page 0..7][offset 0..127][데이터]` 청크들 + `[0xFE][0x55][0x02]` 플러시

## 5. 직접 빌드하기

```bash
gradle assembleDebug     # 또는 Android Studio에서 열고 Run
# 결과: app/build/outputs/apk/debug/app-debug.apk
```

- Kotlin 1.9.24 · AGP 8.5.2 · Gradle 8.7 · JDK 17 · minSdk 26 · targetSdk 34
