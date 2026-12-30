# 신호 안정화기 Pro — 안드로이드 APK 빌드 가이드

이 ZIP 패키지에는 오프라인 단독 실행 번들(`www/`), **GitHub Actions 자동 APK 빌드 워크플로(`.github/workflows/build-android-apk.yml`)**, **자동 네이티브 패치가 포함된 Capacitor 프로젝트**, 그리고 **타 앱 사용·화면 꺼짐 시에도 중단되지 않는** 네이티브 Android Foreground Service(`specialUse|mediaPlayback` + 네이티브 204 자동 인계 엔진)가 모두 포함되어 있습니다.

---

## 방법 1. Termux + GitHub Actions 자동 APK 빌드 (PC 불필요 · 추천)
이 ZIP에는 `.github/workflows/build-android-apk.yml`과 `.gitignore`가 이미 포함되어 있어 Termux에서 GitHub로 푸시하면 클라우드에서 `app-debug.apk`가 자동 빌드됩니다.

1. GitHub 웹사이트에서 새 저장소(예: `signal-stabilizer-apk`)를 생성합니다. (비밀번호 대신 GitHub **Personal Access Token** 발급 필요)
2. Termux에서 아래 명령어를 순서대로 실행합니다.
```bash
pkg update && pkg upgrade -y
pkg install -y git unzip
termux-setup-storage

mkdir -p ~/signal-apk && cd ~/signal-apk
unzip -o ~/storage/downloads/signal-stabilizer-pro-android.zip

git init
git branch -M main
git add .
git commit -m "init: signal stabilizer pro android"
git remote add origin https://github.com/<내계정>/<저장소이름>.git
git push -u origin main
```
   - `git push` 시 사용자명에 GitHub 아이디, 비밀번호 칸에 GitHub **Personal Access Token**을 입력합니다.
   - `.gitignore`가 `node_modules/`·`android/`를 제외하므로 푸시 용량이 가볍고(~400KB) Termux에서도 빠르게 업로드됩니다.
3. 푸시 완료 후 GitHub 저장소 → **Actions** 탭 → **Build Android APK** 실행이 완료(약 2~4분)되면 하단 **Artifacts**의 `signal-stabilizer-pro-apk`를 눌러 APK를 다운로드·설치합니다.

---

## 방법 2. 로컬 PC에서 Capacitor로 APK / AAB 빌드
```bash
npm install
npm run android:init
npm run apk:debug
```
- `npm run android:init` 실행 시 `npx cap add android`와 `npx cap sync android` 후 `scripts/patch-capacitor-android.mjs`가 **자동으로** `capacitor-android/MainActivity.java`, `KeepAliveForegroundService.java`, `AndroidManifest.xml` 백그라운드 서비스·권한을 반영합니다.
- Android Studio에서 열려면 `npx cap open android`를 실행하세요.

---

## 방법 3. Android Studio 네이티브 WebView 직접 빌드
1. 새 Android Studio 프로젝트(Empty Views Activity, Kotlin)를 생성합니다.
2. `android-webview/app-build.gradle.kts`를 참고해 `compileSdk = 34`, `androidx.webkit:webkit:1.12.1`, `androidx.core:core-ktx`, `androidx.appcompat:appcompat`를 반영합니다.
3. 이 ZIP의 `www/` 폴더 전체를 `app/src/main/assets/www/` 위치로 복사합니다.
4. `android-webview/res/drawable/ic_stat_signal_stabilizer.xml`을 `app/src/main/res/drawable/ic_stat_signal_stabilizer.xml`로 복사하고(`www/pwa-512x512.png`를 `app/src/main/res/drawable/ic_signal_stabilizer_large.png`로 추가 가능), `android-webview/AndroidManifest.xml`, `MainActivity.kt`, `KeepAliveForegroundService.kt`를 반영한 뒤 APK를 빌드합니다.

---

## 타 앱 사용 중 종료 방지 & Wi-Fi·모바일(5G/LTE) 초강력 증폭 안내
- **타 앱 사용 중 네이티브 인계 엔진**: 카카오톡·YouTube·카메라 등 무거운 앱 실행으로 Android OS가 WebView 화면 메모리를 회수하더라도, `KeepAliveForegroundService`가 HTTP Keep-Alive 연결 풀(`maxConnections=4`)과 JS-앱 실시간 프로파일 동기화(`setKeepAliveProfile`)를 바탕으로 Wi-Fi(1.5~2.0초)·5G/LTE(2.0~2.8초) 초강력 네이티브 유지를 즉시 인계받습니다.
- **순차 권한 요청 & 배터리 최적화 제외**: 알림 권한과 배터리 최적화 제외 요청이 겹쳐 누락되지 않도록 순차 안내하며, 앱 첫 실행 시 **배터리 최적화 제외(제한 없음)**를 허용하면 제조사(삼성·샤오미) 절전 종료까지 완벽하게 차단됩니다.
- **Wi-Fi + 5G/LTE 듀얼 트랜스포트 증폭**: Wi-Fi에서는 저지연 `WifiLock`과 병렬 듀얼 헤징·예비 소켓 예열이 동시 동작하며, 5G/LTE 이동망에서도 기본 제한 없이 2·3순위 엣지 페일오버와 즉시 듀얼 레이스가 풀가동됩니다(필요 시 효율 탭에서 모바일망 보조 웜업 억제를 수동으로 켤 수 있음).
