@echo off
REM Density Toggle - one-time installer (Windows).
REM
REM   install.bat                     a watch is already connected
REM   install.bat 192.168.1.50:37123  connect to this IP:port, then install
REM
REM Needs Android Platform Tools (adb) on your PATH:
REM   https://developer.android.com/tools/releases/platform-tools
REM See INSTALL.md for how to find the watch's IP:port and pair it.

setlocal
set PKG=com.dt.toggle
set PERM=android.permission.WRITE_SECURE_SETTINGS

where adb >nul 2>nul
if errorlevel 1 (
  echo adb is not installed or not on your PATH.
  echo Get it from https://developer.android.com/tools/releases/platform-tools
  exit /b 1
)

if not exist "%~dp0DensityToggle.apk" (
  echo DensityToggle.apk not found next to this script.
  exit /b 1
)

if not "%~1"=="" (
  echo ==^> Connecting to %~1 ...
  adb connect %~1
)

echo ==^> Installing the app...
adb install -r "%~dp0DensityToggle.apk"
if errorlevel 1 ( echo Install failed - is the watch connected and authorised? & exit /b 1 )

echo ==^> Granting %PERM% ...
adb shell pm grant %PKG% %PERM%

echo ==^> Verifying the grant...
adb shell dumpsys package %PKG% | findstr "WRITE_SECURE_SETTINGS: granted=true"
if errorlevel 1 (
  echo    NOT GRANTED. Re-run this script; if it keeps failing see INSTALL.md.
  exit /b 1
)

echo ==^> Granting usage access ^(foreground-app detection^)...
adb shell appops set %PKG% android:get_usage_stats allow

if "%~2"=="--no-lock-rotation" (
  echo ==^> Rotation lock skipped.
) else (
  echo ==^> Locking rotation upright ^(default^)...
  adb shell settings put system user_rotation 0
  adb shell cmd window fixed-to-user-rotation enabled
  echo    Undo anytime: adb shell cmd window fixed-to-user-rotation disabled
)

echo.
echo Done. Open Density Toggle on the watch and read the grey line at the bottom.
echo The grant survives reboots and updates - no computer needed again.
echo.
echo Escape hatch if the UI gets too small to tap:
echo   adb shell wm density reset
endlocal
