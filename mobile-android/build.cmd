@echo off
rem Сборка APK Wyre для Android.
rem Требует: JDK 17 (JAVA_HOME, Program Files\Java, Android Studio\jbr или android-tools\jdk*),
rem Android SDK в D:\wyre\android-sdk (local.properties), Gradle в D:\wyre\android-tools\gradle-8.9.
rem Подпись берётся из mobile-android\keystore.properties (см. keystore.properties.template).
setlocal
set "ROOT=%~dp0"
if not defined GRADLE_HOME set "GRADLE_HOME=%ROOT%..\android-tools\gradle-8.9"
if not exist "%GRADLE_HOME%\bin\gradle.bat" (
  echo Не найден Gradle: %GRADLE_HOME%\bin\gradle.bat
  exit /b 1
)
if not defined JAVA_HOME if exist "C:\Program Files\Microsoft\jdk-17.0.19.10-hotspot\bin\java.exe" set "JAVA_HOME=C:\Program Files\Microsoft\jdk-17.0.19.10-hotspot"
if not defined JAVA_HOME if exist "C:\Program Files\Android\Android Studio\jbr\bin\java.exe" set "JAVA_HOME=C:\Program Files\Android\Android Studio\jbr"
if not defined JAVA_HOME for /d %%D in ("C:\Program Files\Java\jdk-17*") do if exist "%%~fD\bin\java.exe" set "JAVA_HOME=%%~fD"
if not defined JAVA_HOME for /d %%D in ("C:\Program Files\Eclipse Adoptium\jdk-17*") do if exist "%%~fD\bin\java.exe" set "JAVA_HOME=%%~fD"
if not defined JAVA_HOME for /d %%D in ("%ROOT%..\android-tools\jdk*") do if exist "%%~fD\bin\java.exe" set "JAVA_HOME=%%~fD"
if not defined JAVA_HOME (
  echo JDK 17 не найден. Установите JDK 17 ^(Microsoft OpenJDK 17 или Eclipse Temurin 17^)
  echo и задайте JAVA_HOME, либо положите JDK в android-tools\jdk-17.
  exit /b 1
)
pushd "%ROOT%"
call "%GRADLE_HOME%\bin\gradle.bat" assembleRelease --no-daemon
if errorlevel 1 (
  popd
  exit /b 1
)
popd
node "%ROOT%tools\copy-dist.js"
if errorlevel 1 exit /b 1
endlocal
