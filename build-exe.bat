@echo off
rem ======================================================================================
rem  Builds two Windows installers with a full setup wizard: RoomsServer and RoomsClient.
rem
rem    build-exe.bat            -> dist\RoomsServer-1.0.exe and dist\RoomsClient-1.0.exe
rem                                (wizard: welcome, licence, install folder, shortcuts, progress, finish)
rem    build-exe.bat appimage   -> dist\RoomsServer\ and dist\RoomsClient\ (quick test build, no installer)
rem
rem  Needs: JDK 21 (jpackage), Maven, and WiX Toolset 3.x on PATH (installers only; open a new terminal after installing it).
rem  Files next to this script:  LICENSE.rtf   icons\server.ico   icons\client.ico
rem ======================================================================================
setlocal
set VER=1.0
set VENDOR=Mateusz Mis and Wiktor Malec
set LICENSE=LICENSE.rtf
set ICON_SERVER=icons\server.ico
set ICON_CLIENT=icons\client.ico
rem Do not change these two GUIDs after the first release: Windows uses them to treat a newer version as an upgrade of the same program.
set UUID_SERVER=8b885204-57cc-4c52-9ff9-63ca0fa58023
set UUID_CLIENT=ff8b7eee-1bee-4a41-9d04-de6d7cc4ebd6

set TYPE=exe
if /i "%1"=="appimage" set TYPE=app-image

rem ---- checks -------------------------------------------------------------------------
if /i "%TYPE%"=="exe" (
  where candle.exe >nul 2>nul
  if errorlevel 1 (
    echo ERROR: WiX Toolset 3.x was not found on PATH ^(it is required to build installers^).
    echo        Install it from https://wixtoolset.org and open a new terminal, or run: build-exe.bat appimage
    goto :err
  )
  if not exist "%LICENSE%" (
    echo ERROR: %LICENSE% was not found. The installer shows it on the licence page.
    goto :err
  )
)

rem ---- icons: used when the .ico files exist, otherwise the default Java icon is kept -------
set ICON_S=
set ICON_C=
if exist "%ICON_SERVER%" (set ICON_S=--icon "%ICON_SERVER%") else echo WARNING: %ICON_SERVER% not found, using the default Java icon.
if exist "%ICON_CLIENT%" (set ICON_C=--icon "%ICON_CLIENT%") else echo WARNING: %ICON_CLIENT% not found, using the default Java icon.

rem ---- installer wizard pages (only for TYPE=exe) ---------------------------------------
rem   --license-file          licence page (user must accept)
rem   --win-dir-chooser       "choose install folder" page
rem   --win-shortcut-prompt   page asking whether to create a desktop shortcut
rem   --win-menu/-menu-group  Start menu entry, both programs go to the "Rooms" group
set WIZ_S=
set WIZ_C=
if /i "%TYPE%"=="exe" (
  set WIZ_S=--license-file "%LICENSE%" --win-dir-chooser --win-shortcut --win-shortcut-prompt --win-menu --win-menu-group "Rooms" --win-upgrade-uuid %UUID_SERVER%
  set WIZ_C=--license-file "%LICENSE%" --win-dir-chooser --win-shortcut --win-shortcut-prompt --win-menu --win-menu-group "Rooms" --win-upgrade-uuid %UUID_CLIENT%
)

rem ---- build the two jars, then the two programs --------------------------------------
call mvn -B -q clean package -Dmaven.test.skip=true
if errorlevel 1 goto :err

if exist build-in rmdir /s /q build-in
if exist dist rmdir /s /q dist
mkdir build-in\server build-in\client dist
copy /y target\room-reservation-%VER%-server.jar build-in\server\ >nul
if errorlevel 1 goto :err
copy /y target\room-reservation-%VER%-client.jar build-in\client\ >nul
if errorlevel 1 goto :err

rem The server window stays open on purpose: it prints the generated first-start admin password.
rem Configure the database with the DB_URL, DB_USER and DB_PASS environment variables.
jpackage --type %TYPE% --name univereservat.server --app-version %VER% --vendor "%VENDOR%" --copyright "%VENDOR%" ^
  --description "Rooms reservation server" ^
  --input build-in\server --main-jar room-reservation-%VER%-server.jar --main-class uni.rooms.Server ^
  --win-console %ICON_S% %WIZ_S% --dest dist
if errorlevel 1 goto :err

rem The client finds the server through the ROOMS_HOST / ROOMS_PORT environment variables (default localhost:5555).
jpackage --type %TYPE% --name univereservat.io --app-version %VER% --vendor "%VENDOR%" --copyright "%VENDOR%" ^
  --description "Rooms reservation client" ^
  --input build-in\client --main-jar room-reservation-%VER%-client.jar --main-class uni.rooms.Launcher ^
  %ICON_C% %WIZ_C% --dest dist
if errorlevel 1 goto :err

echo.
echo Done. Output is in the dist folder.
exit /b 0

:err
echo.
echo Build failed.
exit /b 1