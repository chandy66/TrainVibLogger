# TrainVibLogger (500Hz 열차 속도 · 3축 가속도 측정 앱)

## APK 실행파일 빌드 방법

### 방법 1: Android Studio 설치 없이 GitHub에서 APK 자동 생성 (가장 간편)
1. 이 ZIP 파일의 압축을 풉니다.
2. GitHub에 새 저장소(Repository)를 만들고 압축 푼 파일 전체(`.github` 폴더 포함)를 업로드합니다.
3. 저장소 상단의 **Actions** 탭 → **Build Android APK** 실행 완료 대기(약 2분).
4. 하단 **Artifacts**에서 `TrainVibLogger-debug-apk`를 다운로드해 압축을 풀면 `app-debug.apk`가 나옵니다.
5. `app-debug.apk`를 스마트폰으로 옮겨 설치합니다(출처를 알 수 없는 앱 설치 허용 필요).

### 방법 2: PC에서 Android Studio로 직접 APK 생성
1. Android Studio에서 압축을 푼 폴더를 **Open** 합니다.
2. 상단 메뉴 **Build → Build Bundle(s) / APK(s) → Build APK(s)** 클릭.
3. 완료 후 `app/build/outputs/apk/debug/app-debug.apk` 파일을 스마트폰으로 복사하여 설치합니다.

## CSV 저장 위치
- 스마트폰 내부 저장소: `Android/data/com.example.trainviblogger/files/Documents/train_500hz_YYYYMMDD_HHMMSS.csv`
