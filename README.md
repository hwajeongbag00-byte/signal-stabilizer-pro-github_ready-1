# 신호 안정화기 Pro (GitHub 자동 빌드 패키지)

Wi-Fi·5G/LTE 듀얼 트랜스포트 초강력 신호 유지·병렬 헤징·선제 스파이크 가드 및 네이티브 Android 백그라운드 서비스(`http.keepAlive` 연결 풀 & 실시간 프로파일 동기화)를 포함한 **GitHub 저장소 업로드 전용 패키지**입니다.

## 포함된 구성
- `www/`: 오프라인·PWA·Android WebView 공용 실행 번들 (`index.html`, `sw.js`, `manifest.webmanifest`, 아이콘)
- `.github/workflows/build-android-apk.yml`: GitHub Actions 클라우드 APK 자동 빌드 (+ Gradle 캐시, Web 번들 아티팩트, `v*` 태그 릴리스 자동 업로드)
- `.github/workflows/deploy-github-pages.yml`: `www/` 폴더 GitHub Pages PWA 자동 배포
- `capacitor-android/` & `scripts/patch-capacitor-android.mjs`: 네이티브 Foreground Service(`specialUse|mediaPlayback` + HTTP keep-alive 3노드 듀얼 인계 루프) 자동 패치
- `android-webview/`: Android Studio Kotlin 직결 빌드용 네이티브 템플릿

## Termux에서 GitHub로 바로 빌드하기
```bash
pkg update && pkg install -y git unzip
termux-setup-storage
mkdir -p ~/signal-github && cd ~/signal-github
unzip -o ~/storage/downloads/signal-stabilizer-pro-github.zip
git init && git branch -M main
git add . && git commit -m "feat: signal stabilizer pro github build"
git remote add origin https://github.com/<아이디>/<저장소>.git
git push -u origin main
```
자세한 안내는 `GITHUB_BUILD_GUIDE.md`를 참고하세요.
