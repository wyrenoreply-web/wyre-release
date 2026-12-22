@echo off
rem Builds the release APK and publishes it to the local update feed.
rem versionCode/versionName are bumped by hand in mobile-android\app\build.gradle.
rem Feed directory: %UPDATES_DIR%\android (default D:\wyre\updates\android).
setlocal
set "ROOT=%~dp0.."
if "%UPDATES_DIR%"=="" set "UPDATES_DIR=%ROOT%\updates"
call "%ROOT%\mobile-android\build.cmd"
if errorlevel 1 (
  echo Ошибка сборки APK.
  exit /b 1
)
node "%ROOT%\scripts\release-android.mjs"
if errorlevel 1 exit /b 1
endlocal
