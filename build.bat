@echo off
chcp 65001 >nul 2>&1
setlocal enabledelayedexpansion
set "JAVA_HOME=C:\jenv\jdk\jdk17"
echo Using JDK: %JAVA_HOME%

rem ── BHBox 插件构建脚本（聚合 Gradle 工程）────────────────
rem   本目录 bhbox-plugin 为聚合工程，settings.gradle 自动扫描 bhbox-plugin-*\app
rem   APK 输出到 BHBox\apk\plugins\

cd /d "%~dp0"

rem ── Path constants ────────────────────────────────────
set "ROOT_DIR=%~dp0.."
set "PLUGIN_APK_DIR=%ROOT_DIR%\apk\plugins"

rem ── Build type: release / debug, toggle via [t] ────────
set "BUILD_TYPE=release"

rem ── Auto scan plugin dirs（与 settings.gradle 自动扫描规则一致）──
set "PLUGIN_COUNT=0"
for /d %%d in ("%~dp0bhbox-plugin-*") do (
    if exist "%%d\app\build.gradle" (
        set "base=%%~nxd"
        set "name=!base:bhbox-plugin-=!"
        set /a "PLUGIN_COUNT+=1"
        set "PLUGIN_NAME_!PLUGIN_COUNT!=!name!"
        set "PLUGIN_DIR_!PLUGIN_COUNT!=%%d"
    )
)

:menu
echo.
echo  ============================
echo  *    BHBox 插件构建工具      *
echo  *   Build Type: !BUILD_TYPE!
echo  ============================ （聚合工程，输出到 apk\plugins\）
echo.
set /a "opt=1"
for /l %%i in (1,1,%PLUGIN_COUNT%) do (
    echo  [!opt!] Plugin - !PLUGIN_NAME_%%i! ^(!BUILD_TYPE!^)
    set /a "opt+=1"
)
echo  [a] Plugin - All (!BUILD_TYPE!)
echo  [t] Toggle Debug/Release
echo  [0] Exit
echo.

set /p "choice=Select (e.g. 1 3): "

set "BUILD_ALL_PLUGINS=0"

rem Handle exit / toggle first
for %%c in (%choice%) do (
    if "%%c"=="0" exit /b 0
    if /i "%%c"=="t" (
        if "!BUILD_TYPE!"=="release" ( set "BUILD_TYPE=debug" ) else ( set "BUILD_TYPE=release" )
        goto :menu
    )
)

rem Init plugin switches
for /l %%i in (1,1,%PLUGIN_COUNT%) do set "BUILD_P_%%i=0"

rem Parse selections
for %%c in (%choice%) do (
    if /i "%%c"=="a" set "BUILD_ALL_PLUGINS=1"
    if %%c GEQ 1 if %%c LEQ %PLUGIN_COUNT% set "BUILD_P_%%c=1"
)

if "!BUILD_ALL_PLUGINS!"=="1" for /l %%i in (1,1,%PLUGIN_COUNT%) do set "BUILD_P_%%i=1"

rem Check selection
set "ANY_BUILD=0"
for /l %%i in (1,1,%PLUGIN_COUNT%) do if "!BUILD_P_%%i!"=="1" set "ANY_BUILD=1"
if "!ANY_BUILD!"=="0" (
    echo Nothing selected.
    goto menu
)

if not exist "%PLUGIN_APK_DIR%" mkdir "%PLUGIN_APK_DIR%"

rem ═══════════════════════════════════════════════════════════════
rem  Clean old APK
rem ═══════════════════════════════════════════════════════════════
echo.
echo == Clean old APK...
for /l %%i in (1,1,%PLUGIN_COUNT%) do (
    if "!BUILD_P_%%i!"=="1" if exist "%PLUGIN_APK_DIR%\!PLUGIN_NAME_%%i!.apk" del /q "%PLUGIN_APK_DIR%\!PLUGIN_NAME_%%i!.apk"
)

rem ═══════════════════════════════════════════════════════════════
rem  Build plugins（聚合工程：逐个调用聚合 gradle）
rem ═══════════════════════════════════════════════════════════════
for /l %%i in (1,1,%PLUGIN_COUNT%) do (
    if "!BUILD_P_%%i!"=="1" (
        echo.
        echo == Building Plugin: !PLUGIN_NAME_%%i! ^(!BUILD_TYPE!^) ...
        cd /d "%~dp0"
        set GRADLE_OPTS=-Dfile.encoding=UTF-8 -Dsun.jnu.encoding=UTF-8
        call gradlew.bat :bhbox-plugin-!PLUGIN_NAME_%%i!:app:assemble!BUILD_TYPE! --no-build-cache
        if errorlevel 1 (
            echo Plugin !PLUGIN_NAME_%%i! build FAILED!
            goto menu
        )
        rem Collect APK from output dir matching BUILD_TYPE
        pushd "!PLUGIN_DIR_%%i!\app\build\outputs\apk\!BUILD_TYPE!" || echo    WARN: apk dir missing: !PLUGIN_NAME_%%i!
        for %%f in (*.apk) do (
            copy /y "%%f" "%PLUGIN_APK_DIR%\!PLUGIN_NAME_%%i!.apk" >nul
            echo    %%~nxf -^> !PLUGIN_NAME_%%i!.apk
        )
        popd
    )
)

rem ═══════════════════════════════════════════════════════════════
rem  Build results
rem ═══════════════════════════════════════════════════════════════
echo.
echo == Done:
if exist "%PLUGIN_APK_DIR%" (
    for %%f in ("%PLUGIN_APK_DIR%\*.apk") do echo   %%~zf bytes  plugins\%%~nxf
)

echo.
goto menu
