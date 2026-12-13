@echo off
rem Builds Windows launchers for the server and client.
rem   build-exe.bat              -> dist\RoomsServer and dist\RoomsClient app images
rem   build-exe.bat installer    -> dist\RoomsServer-1.0.exe and dist\RoomsClient-1.0.exe installers
rem Needs JDK 21 (jpackage), Maven, and WiX Toolset 3.x for installer mode.
setlocal
set VER=1.0
set TYPE=app-image
set EXTRA=
if /i "%1"=="installer" (
  set TYPE=exe
  set EXTRA=--win-shortcut --win-menu
)

call mvn -B -q clean package -Dmaven.test.skip=true
if errorlevel 1 goto :err

if exist build-in rmdir /s /q build-in
if exist dist rmdir /s /q dist
mkdir build-in\server build-in\client dist
copy /y target\room-reservation-%VER%-server.jar build-in\server\ >nul
if errorlevel 1 goto :err
copy /y target\room-reservation-%VER%-client.jar build-in\client\ >nul
if errorlevel 1 goto :err

rem The server console displays the generated first-start admin password.
rem Configure the database with DB_URL, DB_USER, and DB_PASS.
jpackage --type %TYPE% --name RoomsServer --app-version %VER% --input build-in\server --main-jar room-reservation-%VER%-server.jar --main-class uni.rooms.Server --win-console --dest dist %EXTRA%
if errorlevel 1 goto :err

rem Client server address: ROOMS_HOST / ROOMS_PORT (defaults to localhost:5555).
jpackage --type %TYPE% --name RoomsClient --app-version %VER% --input build-in\client --main-jar room-reservation-%VER%-client.jar --main-class uni.rooms.Launcher --dest dist %EXTRA%
if errorlevel 1 goto :err

echo.
echo Done. Output is in the dist folder.
exit /b 0

:err
echo.
echo Build failed.
exit /b 1
