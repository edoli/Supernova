# 화면 구조 조회 실기기 검증

[결과와 실험 조건](../../../docs/agent-screen-automation.ko.md#ui-구조를-읽는-두-방식의-안정성)을 참조한다. 기본 측정은 모델에 화면을 보내지 않는다. 실험은 Android 17 arm64 기기와 Windows PowerShell, JDK 17, Android SDK 37.0 및 Build Tools 37.0.0을 사용했다. ANDROID_HOME, JAVA_HOME, ANDROID_SERIAL을 지정하고 저장소 루트에서 실행한다.

## 준비

[실험 빌드 설치 절차](../../../docs/screen-lab.ko.md#재현)에 따라 `-PscreenLab` Agent와 테스트 APK를 동일한 개발 키로 서명해 설치한다. 일반 배포판에는 실험용 진입점이 없다. Agent는 기존 로그인, 알림 권한과 **Supernova 앱 조작** 연결이 필요하다. 실행 중인 Porter와 다른 UI 자동화 도구를 종료하고 테스트 기기를 잠금 해제한다.

테스트 앱은 아래처럼 빌드한다. 여기서는 표준 Android 개발 키로 서명된 Agent를 가정한다. 배포용 키를 사용하지 않는다.

```powershell
$work = New-Item -ItemType Directory -Force local/screen-lab/stability
Copy-Item tools/agent/porter-ui-lab/fixture/* $work.FullName
$bt = "$env:ANDROID_HOME/build-tools/37.0.0"
$android = "$env:ANDROID_HOME/platforms/android-37.0/android.jar"
Push-Location $work.FullName
try {
    & "$bt/aapt2.exe" link -I $android -o unsigned.apk --manifest AndroidManifest.xml
    & "$env:JAVA_HOME/bin/javac.exe" --release 8 -classpath $android Board.java
    & "$bt/d8.bat" --lib $android --min-api 30 Board.class
    & "$env:JAVA_HOME/bin/jar.exe" uf unsigned.apk classes.dex
    & "$bt/apksigner.bat" sign --ks "$env:USERPROFILE/.android/debug.keystore" --ks-pass pass:android --out fruit.apk unsigned.apk
    & "$bt/apksigner.bat" verify --print-certs fruit.apk
    adb install fruit.apk
} finally { Pop-Location }
```

## 같은 버튼 조회와 클릭

1. 셸 구간은 `adb shell am start -W -S -n com.supernova.controlsfixture/.Board`로 시작한다. Step 0이 보이면 `./tools/agent/porter-ui-lab/run-shell.ps1 -Measure`를 실행한다. 인수 없이 실행하면 조회만 한다. 결과는 local/screen-lab/porter-ui-lab 아래에 생성된다.
2. Agent 구간은 `adb shell am start -W -n com.supernova.agent/.NativeStabilityActivity --ei batch 1`을 실행한다. `adb logcat -d -v raw -s SupernovaStable:I`에서 해당 배치 완료를 확인한 후 번호를 2, 3으로 바꾸어 각각 실행한다. 한 구간에 30행이 기록되며 필드 순서는 batch, step, readMs, clickAckMs, polls, ok다.
3. 실험에서는 셸 → Agent → Agent → 셸 순으로 두 번씩 측정했다. 셸은 10회마다 UiAutomation 연결을 다시 열며 Agent는 기존 접근성 연결을 유지하고 각 묶음 시작 시 앱을 초기화한다.

## Porter 서버 통합 확인

`python tools/agent/porter-ui-lab/trees.py`는 실제 Porter 서버를 기동하고 두 테스트 앱에서 각각 10번 조회한다. Android 계측 도구와 Porter 사이의 자동화 연결 충돌을 피하기 위해 별도 ADB 명령으로 서버를 시작한다. 계측 프로세스에서 Agent 서비스가 연결되지 않은 경우도 측정할 수 있다. 기기 설정은 변경하지 않는다.

`--live read` 또는 `--live phone`을 명시할 때만 테스트 화면이 기존 로그인으로 실제 Skydive에 전송된다. 구독 사용량이 발생할 수 있다. read는 가상 화면의 가운데 항목을 확인하며 phone은 물리 화면 전용 테스트 앱의 가운데 탭 한 번만 자동 승인한다.

종료 후 실험용 com.supernova.controlsfixture와 com.supernova.agent.test를 제거하고 일반 릴리스 APK로 복원한다.
