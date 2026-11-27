@echo off
setlocal
rem ============================================================
rem  Host Monitor beta1.4.3 - Android (Rust/JNI) one-shot build
rem
rem  Prerequisites (already installed on this machine):
rem    Rust stable + rustup target aarch64-linux-android
rem    cargo-ndk, Android SDK (platform 36, build-tools 36), JDK 21
rem    NDK 27.3.13750724  (r27+, needed for 16KB page alignment)
rem
rem  Output: dist\xiaozhushou-monitor-android-1.4.3.apk
rem
rem  This is an INDEPENDENT branch: it never touches
rem  D:\xiaozhushou_monitor_rust (desktop) or the Python/Chaquopy app.
rem ============================================================
cd /d "%~dp0.."

set "ANDROID_HOME=D:\Android\Sdk"
set "ANDROID_SDK_ROOT=D:\Android\Sdk"
set "ANDROID_NDK_HOME=D:\Android\Sdk\ndk\27.3.13750724"
set "ANDROID_NDK_ROOT=%ANDROID_NDK_HOME%"
set "NDK_HOME=%ANDROID_NDK_HOME%"
set "JAVA_HOME=C:\Program Files\Eclipse Adoptium\jdk-21.0.13.9-hotspot"
set "PATH=%USERPROFILE%\.cargo\bin;%PATH%"
set "CARGO_BUILD_JOBS=1"

echo [1/3] Building libxmm_android.so for arm64-v8a (API 33+) ...
cd rust
cargo ndk -t arm64-v8a -P 33 -o ..\android\app\src\main\jniLibs build --release
if errorlevel 1 goto :err
cd ..

echo [2/3] Gradle assembleRelease ...
cd android
call gradlew.bat assembleRelease --no-daemon
if errorlevel 1 goto :err
cd ..

echo [3/3] Copying APK into dist\ ...
if not exist "dist" mkdir "dist"
copy /Y "android\app\build\outputs\apk\release\app-release.apk" "dist\xiaozhushou-monitor-android-1.4.3.apk" >nul
if errorlevel 1 goto :err
echo.
echo Done: dist\xiaozhushou-monitor-android-1.4.3.apk
echo Check: aapt dump badging dist\xiaozhushou-monitor-android-1.4.3.apk
exit /b 0

:err
echo.
echo *** BUILD FAILED ***
exit /b 1
