# SenseLoop 시연용 로컬 서버

목표는 **07번 근처 한 장소에서 두 장면을 찍는 것**이다. 32번은 모의 지점으로 배치하고 07번은 실제 GPS와 BLE로 검증한다. 실기기 담당자는 USB 연결이 가능한 노트북, Android 폰, 데이터 케이블을 가져간다. 촬영 서버와 관리자 화면은 촬영 PC에서 실행한다. 관리자 로그인 정보와 기기 식별자가 나오지 않게 화면을 잘라서 녹화한다.

- **SenseLoop-Filming.html**을 브라우저로 열면 촬영표가 나온다.
- **SenseLoop.srt**는 3분 편집본용 한국어 자막이다. 실제 결과에 맞게 자막을 조정한다.
- **filming.py**는 실행할 때마다 새 임시 SQLite DB를 만들고 종료하면서 지운다. 기존 DB 경로를 지정할 수 없다. 이 파일은 운영 서버에 넣지 않는다.

## 1. PC에서 한 번 준비

Android 빌드가 되는 Windows PC에 Git, Python 3.12, JDK 17 이상, Android SDK 35, adb를 준비한다. 기존 SenseLoop 저장소 루트에서 PowerShell을 열고 촬영 브랜치를 새 작업 폴더에 받는다. 기존 작업 폴더에서 하던 작업은 그대로 이어갈 수 있다.

~~~powershell
git fetch origin refs/heads/demo/filming-rehearsal:refs/remotes/origin/demo/filming-rehearsal
git worktree add --detach ..\senseloop-film origin/demo/filming-rehearsal
Set-Location ..\senseloop-film
py -3.12 -m venv .venv
.\.venv\Scripts\python.exe -m pip install fastapi==0.141.1 starlette==1.6.0 uvicorn==0.52.1 httpx==0.28.1 pydantic==2.13.4
.\.venv\Scripts\python.exe -B .\demo\filming\filming.py --check
~~~

진행 마지막에 PASS가 뜨는지 확인한다. 위 패키지 버전은 이 로컬 검증에 쓴 조합이다. 저장소의 운영 의존성 파일은 그대로 둔다. 이 단계의 좌표와 패킷은 전부 가상이다. API 호출과 상태 판정, 지도 범례 HTML, 두 몬스터, 도감, 강화까지 검사하고 DB를 폐기한다.

이미 촬영 폴더와 촬영 APK가 있으면 기존 영상을 저장하고 서버를 Ctrl+C로 종료한 뒤 촬영 폴더에서 아래 명령으로 이번 변경을 받는다. 추천 장소와 직접 고르기 목록은 기존 촬영 APK에서도 갱신된다. 두 목록에 있는 센서를 지도에서도 추천 핀으로 표시하려면 3단계에서 최신 촬영 APK를 빌드한다. 5단계에서 기존 촬영 앱 데이터를 초기화한 뒤 2단계의 좌표 확인, 3단계의 USB 연결과 서버 실행을 진행한다.

~~~powershell
git fetch origin demo/filming-rehearsal
git switch --detach FETCH_HEAD
~~~

## 2. 실기기용 위치 파일

팀이 확보한 `coordinates.json`을 촬영 PC의 다운로드 폴더에 둔다. `sensors` 배열에서 `sensorId`, `latitude`, `longitude`를 읽는다. `status` 필드가 있으면 `AVAILABLE` 행만 사용한다. 위치를 확보한 27대가 캠퍼스 지도 범위에 있어야 한다. 좌표가 없는 11·19·24·25·27·30·34는 지도에서 제외된다.

~~~powershell
$coords = "$HOME\Downloads\coordinates.json"
.\.venv\Scripts\python.exe -B .\demo\filming\filming.py --check --coords $coords --stage-at-07
~~~

`--stage-at-07`은 32번 시연 위치를 07번과 같은 좌표로 옮긴다. 15번을 포함한 나머지 센서는 위치 파일의 좌표를 사용한다. 원본 파일에는 쓰지 않는다. 두 핀이 묶이면 묶음을 눌러 번호를 고른다. 32번은 가상 지점으로 표시하고 BLE 대상은 opensrc4를 유지한다. 촬영 지점에서 opensrc4가 들리는지 리허설 때 확인한다.

## 3. 촬영 APK와 로컬 서버

Android Studio에서 촬영 작업 폴더의 `android`를 열거나 `ANDROID_HOME`으로 SDK를 연결한다. `senseloopFilming` 옵션으로 촬영용 앱을 빌드한다. 이 옵션은 패키지에 `.filming`을 붙이고 앱을 USB로 연결한 PC의 8765번 포트에 연결한다. 연구실 업로드는 꺼진다.

~~~powershell
Push-Location .\android
.\gradlew.bat :app:assembleDebug -PsenseloopFilming=true
Pop-Location
~~~

`BUILD SUCCESSFUL`을 확인한 뒤 USB 디버깅을 켠 Android 기기에 APK를 설치한다. USB를 다시 연결할 때마다 reverse 명령을 반복한다.

~~~powershell
adb devices
adb install -r .\android\app\build\outputs\apk\debug\app-debug.apk
adb reverse tcp:8765 tcp:8765
.\.venv\Scripts\python.exe -B .\demo\filming\filming.py --serve --coords $coords --stage-at-07
~~~

서버 창은 켜 둔다. 서버가 실행된 뒤 **다른 PowerShell 창**에서 촬영용 앱을 직접 연다. 두 APK의 표시 이름은 같을 수 있다.

~~~powershell
adb shell am start -n kr.ac.cbnu.senseloop.filming/kr.ac.cbnu.senseloop.MainActivity
~~~

PC에서 [촬영 관리자](http://localhost:8765/admin/)를 연다. 아이디는 `demo`로 채워져 있다. **현재 촬영 서버 PowerShell 창의 Password 뒤에 나온 값**을 입력하면 지도로 이동한다. 운영 계정이나 이전 실행의 비밀번호는 사용할 수 없다. 서버를 재시작한 뒤에는 로그인 탭을 새로고침한다. 주소는 localhost로 통일한다. 새로고침할 때마다 화면의 기준 시각과 선택 센서를 확인한다.

브라우저로 `/` 또는 `/admin/sensors`를 열어도 운영 화면과 같은 **캠퍼스 센서 현황**으로 이동한다. 이전 버전에서 흰 바탕의 간이 표가 보이면 서버를 종료하지 말고 표 위의 **센서 필터 및 측정 이력**을 누른다. 같은 세션에서 현재 탐험 기록을 유지한 채 대시보드로 이동할 수 있다. 서버를 다시 시작하면 임시 DB가 초기화된다.

| 촬영할 탭 | 로그인 후 열 주소 |
|---|---|
| 지도 전체 | http://localhost:8765/admin/#campus-map |
| 32번 판정 | http://localhost:8765/admin/?sensor=sensor+32&panel=overview#sensor-detail-title |
| 07번 개요 | http://localhost:8765/admin/?sensor=sensor+07&panel=overview#sensor-detail-title |
| 07번 현장 검증 | http://localhost:8765/admin/?sensor=sensor+07&panel=field#sensor-detail-title |

## 4. 촬영 성공 조건과 주의점

- **첫 화면**　지도의 정상 23·보류 2·주의 2·점검 후보 0을 확인한다. 32번과 07번 개요는 플레이 전 미리 녹화한다. 전체 통계는 위치가 없는 7대까지 포함한다.
- **탐험 목록**　촬영 서버는 추천 장소에 32번, 07번, 10번을 순서대로 표시한다. 직접 고르기에서는 좌표가 있는 27대가 센서 번호 순서로 표시된다. 재탐험 대기 중인 센서는 남은 시간을 표시한다.
- **첫 판**　32번만 선택한다. GPS 인증부터 완료까지 대상 opensrc4 광고가 한 번도 잡히지 않아야 한다. 다른 센서인 opensrc1이 잡혀도 된다. 블루투스는 계속 켜 두고 앱을 전면에 유지한다. 기본 GPS는 거리 50m 이내, 정확도 오차 30m 이내다. 고스트 인정에는 오차 ≤ 20m, 거리 + 오차 ≤ 40m인 유효 미수신 구간이 최소 70초 필요하다. Lv.1은 HP 75를 소진하는 데 유효 채굴 75초가 필요하다. 두 시간은 동시에 쌓인다. 처음 25초 동안 거리 25m, 오차 16m라면 채굴은 되지만 미수신 인정 시간은 쌓이지 않는다. 이후 조건을 만족하면 채굴 시작 95초에 고스트 조건이 충족된다.
- **판정 변경**　이전 약 1시간 전 기록은 다른 참여자의 가상 세션이다. 24시간 창 안의 독립 미수신 두 건으로 점검 후보가 된다. 동일 참여자는 관측 간격이 6시간 이상이어야 독립으로 인정된다. 재참여 쿨타임 30분과 다르다. 첫 판에는 대상 BLE 측정값이 없어 Mobile 업로드 장면을 넣지 않는다.
- **강화**　별그림자와 11/12를 촬영한 뒤 상점에서 3,000코인으로 Lv.1 → 2를 한 번만 누른다. 지갑은 20,000코인으로 시작하며 10종의 생산 정산과 보상으로 잔액이 달라진다. Lv.2 → 3은 12,000코인이 든다.
- **두 번째 판**　07번의 opensrc1 측정 시각, 온도, eCO₂가 유효한지 리허설에서 확인한다. Lv.2는 유효 채굴 62.5초다. 성공하면 숲의수호를 얻는다. 현장 BLE 근거가 채워지고 다른 활성 문제가 없어야 정상이다. 몬스터 획득만으로 정상 판정을 보장하지 않는다. 측정이 오래됐거나 오류가 있으면 실제 판정을 그대로 두고 원인을 확인한다.
- **마지막 화면**　새로고침해 32번 점검 후보와 07번 정상을 확인한다. 재평가 대기열은 2초마다 확인하고 전체 분석은 약 60초마다 진행한다. 종료 즉시 바뀌지 않으면 다음 갱신 후 다시 확인한다. 07번은 적격 관측이 먼저 들어와 완료 전에 정상으로 바뀔 수도 있다. 지도의 정상 24·보류 1·주의 1·점검 후보 1과 도감 12/12를 녹화한다.
- **촬영 시간**　Direct·Mobile History는 시작 시 한 번 만든 모의 이력이다. Map은 로컬에서 약 61초마다 갱신한다. 한 세트는 30분 이내에 마치길 권장한다. 두 시간이 지나면 History가 오래된 것으로 처리될 수 있다.

## 5. 재촬영

영상 파일을 별도 저장하고 PC 서버 창에서 Ctrl+C를 누른다. 서버를 다시 실행하면 전체 판정·이전 계정·세션이 새로 만들어진다. 전체 재촬영 시에만 아래 두 명령을 사용한다. 두 번째 명령은 **촬영 전용 앱의 로컬 데이터만 지운다.** 패키지 이름 끝의 .filming을 반드시 유지한다. 운영 앱에는 실행하지 않는다.

~~~powershell
adb shell am force-stop kr.ac.cbnu.senseloop.filming
adb shell pm clear kr.ac.cbnu.senseloop.filming
~~~

3단계의 adb reverse와 서버 실행부터 반복하고 새 비밀번호로 로그인한다. 앱만 초기화하면 첫 판의 서버 기록은 남으므로 처음 상태로 돌아가지 않는다. 촬영이 끝나면 서버를 닫고 adb reverse --remove tcp:8765 로 연결을 정리한다.

## 모의 입력과 검증 범위

- 시작 시 별도 임시 DB에 정상 23대의 관측, 10번의 지연, 32번의 지연과 미수신 1건, 07·15번의 현장 근거 부족을 준비한다. 센서 판정과 보상 완료는 기존 코드가 수행한다. 07번의 기존 Mobile 이력도 모의 자료다. APK는 SenseLoop 로컬 서버에 관측을 보내며 외부 연구실로의 업로드는 끈다.
- 이력의 가스 종류는 촬영 데이터에 한해 명시한다. 실제 연구실 co2 필드만으로는 가스 종류가 확정되지 않아 운영에서는 BLE 수신 후에도 보류될 수 있다. Direct 36시간 미수신이 확인되면 이미 점검 후보라서 시작 장면에 맞지 않는다.
- 촬영용 임시 DB에서 32번·07번의 알 등급만 레전드로 고정한다. 도감에서 비운 두 종은 레전드 고스트 별그림자와 레전드 땅 숲의수호다. 실제 관측이 시나리오와 다르면 다른 속성이 나올 수 있다. 별도의 온도 기준을 발행하지 않아 수신 성공 때 기존 EARTH 기본값을 사용한다. 게임 확률과 운영 센서 상태에 관한 통계로 이 시연을 인용하지 않는다.
- 로컬 검증은 Python 3.12, 임시 DB, 서버 API, 합성 관측, 관리자 HTML 기준이다. Windows PowerShell, APK 빌드·설치, 브라우저 표시, 실외 GPS 및 실물 BLE는 촬영 PC와 폰에서 별도로 리허설해야 한다. 실제 좌표 파일은 키트에 포함되지 않는다.

코드 기준은 [관리자 지도 PR #80](https://github.com/projectjunsilva/senseloop/pull/80)과 [게임 지도 PR #83](https://github.com/projectjunsilva/senseloop/pull/83)이다. [미수신 독립성](https://github.com/projectjunsilva/senseloop/blob/01f4fc78351e8ad9285efbf55b9e58b5c3b61f9c/backend/sensor_read_model.py#L217-L242), [상태 결정](https://github.com/projectjunsilva/senseloop/blob/01f4fc78351e8ad9285efbf55b9e58b5c3b61f9c/backend/sensor_read_model.py#L351-L367), [완료 검증](https://github.com/projectjunsilva/senseloop/blob/01f4fc78351e8ad9285efbf55b9e58b5c3b61f9c/backend/main.py#L1272-L1338), [도감과 경제](https://github.com/projectjunsilva/senseloop/blob/01f4fc78351e8ad9285efbf55b9e58b5c3b61f9c/backend/game_economy.py#L9-L24)에서 확인할 수 있다.
