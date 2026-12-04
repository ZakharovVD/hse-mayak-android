@echo off
setlocal
set "MAYAK_LINK_QA=1"
set "profile=chat"
set "kit=chat-stability"
set "listening="
if exist "%~dp0artifacts\ultrasonic\app-debug.apk" (
    set "profile=ultra"
    set "kit=ultrasonic"
    set "listening=--listen-check"
)
if exist "%~dp0artifacts\ultrasonic-high\app-debug.apk" (
    set "profile=ultra"
    set "kit=ultrasonic-high"
    set "listening=--listen-check"
)
if exist "%~dp0artifacts\chat-live\Mayak-chat-QA.apk" if exist "%~dp0artifacts\chat-live\app-debug-androidTest.apk" (
    set "profile=ultra"
    set "kit=chat-live"
    set "listening=--listen-check"
)
if exist "%~dp0artifacts\chat-retry\Mayak-chat-QA.apk" if exist "%~dp0artifacts\chat-retry\app-debug-androidTest.apk" (
    set "profile=ultra"
    set "kit=chat-retry"
    set "listening=--listen-check"
)
where adb.exe >nul 2>nul
if not errorlevel 1 goto python
for %%D in ("%ANDROID_HOME%" "%ANDROID_SDK_ROOT%" "%LOCALAPPDATA%\Android\Sdk" "%USERPROFILE%\Android\Sdk") do if exist "%%~D\platform-tools\adb.exe" (
    set "PATH=%%~D\platform-tools;%PATH%"
    goto python
)
:python
where py.exe >nul 2>nul
if errorlevel 1 (set "interpreter=python") else (set "interpreter=py -3")
if "%~1"=="" goto run
%interpreter% -X utf8 -B "%~dp0tools\test_link.py" --profile %profile% --apk-dir "%~dp0artifacts\%kit%" --out "%~dp0artifacts\chat-results" %*
exit /b %errorlevel%
:run
%interpreter% -X utf8 -B "%~dp0tools\test_link.py" run --profile %profile% %listening% --apk-dir "%~dp0artifacts\%kit%" --out "%~dp0artifacts\chat-results"
exit /b %errorlevel%
