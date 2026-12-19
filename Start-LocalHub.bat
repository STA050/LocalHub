@echo off
title LocalHub
cd /d "%~dp0"

REM LocalHub one-click launcher (pure ASCII for maximum compatibility)
REM Node check order: bundled .\node\node.exe -> system Node (>=22.5)
REM -> neither found: auto-download Node into .\node\ (once, SHA256 verified)
REM Browser auto-opens, closing this window stops the server

set "NODE_VER=v24.24.0"
set "CHECK_JS=const p=process.versions.node.split('.').map(Number);if(p[0]<22||(p[0]===22&&p[1]<5))process.exit(1);require('node:sqlite')"

set "NODE_EXE="
if exist "%~dp0node\node.exe" (
  "%~dp0node\node.exe" -e "%CHECK_JS%" >nul 2>nul
  if not errorlevel 1 set "NODE_EXE=%~dp0node\node.exe"
)
if not defined NODE_EXE (
  where node >nul 2>nul
  if not errorlevel 1 (
    node -e "%CHECK_JS%" >nul 2>nul
    if not errorlevel 1 set "NODE_EXE=node"
  )
)
if not defined NODE_EXE goto download
goto havemode

:download
echo.
echo  No usable Node.js found (22.5+ required). Downloading %NODE_VER% ...
echo  This happens only once; it will be saved in the node\ folder.
set "NODE_ARCH=x64"
set "NODE_SHA=97cde0e6f2bfc44422cdb37ea507ca06f257b8bd70852ee532d44684e46561fc"
if /i "%PROCESSOR_ARCHITECTURE%"=="ARM64" (
  set "NODE_ARCH=arm64"
  set "NODE_SHA=e182bd1026a6811c5ef22d8380dcc0bbb78006f752ee911f830f9b418e0da22f"
)
set "NODE_FILE=node-%NODE_VER%-win-%NODE_ARCH%.zip"
"%SystemRoot%\System32\WindowsPowerShell\v1.0\powershell.exe" -NoProfile -Command ^
  "$ErrorActionPreference='Stop'; $ProgressPreference='SilentlyContinue';" ^
  "[Net.ServicePointManager]::SecurityProtocol=[Net.SecurityProtocolType]::Tls12;" ^
  "$urls=@('https://npmmirror.com/mirrors/node/%NODE_VER%/%NODE_FILE%','https://nodejs.org/dist/%NODE_VER%/%NODE_FILE%');" ^
  "$ok=$false; foreach($u in $urls){ try{ Write-Host ('Downloading: '+$u); Invoke-WebRequest -Uri $u -OutFile 'node-download.zip' -UseBasicParsing; $ok=$true; break }catch{ Write-Host 'Failed, trying next source...' } };" ^
  "if(-not $ok){ exit 1 };" ^
  "$h=(Get-FileHash 'node-download.zip' -Algorithm SHA256).Hash.ToLower();" ^
  "if($h -ne '%NODE_SHA%'){ Write-Host 'SHA256 mismatch'; exit 2 };" ^
  "Write-Host 'SHA256 OK, extracting...';" ^
  "Expand-Archive -Path 'node-download.zip' -DestinationPath 'node-extract' -Force;" ^
  "New-Item -ItemType Directory -Force -Path 'node' | Out-Null;" ^
  "Copy-Item 'node-extract\node-%NODE_VER%-win-%NODE_ARCH%\node.exe' 'node\node.exe' -Force;" ^
  "Remove-Item 'node-download.zip','node-extract' -Recurse -Force"
if errorlevel 1 goto downloadfail
"%~dp0node\node.exe" -e "%CHECK_JS%" >nul 2>nul
if errorlevel 1 goto downloadfail
set "NODE_EXE=%~dp0node\node.exe"
echo  Node ready. Future starts will not download again.

:havemode
if not exist node_modules (
  echo  [ERROR] node_modules missing. Please use the complete portable package.
  pause
  exit /b 1
)

REM Informational pre-check: another LocalHub may already be running.
"%SystemRoot%\System32\WindowsPowerShell\v1.0\powershell.exe" -NoProfile -Command "if (Get-NetTCPConnection -LocalPort 5217 -State Listen -ErrorAction SilentlyContinue) { exit 1 } else { exit 0 }" >nul 2>nul
if not errorlevel 1 goto startnow
echo.
echo  [HINT] Port 5217 appears busy - another LocalHub may already be running.
echo  Trying to start anyway ... if it fails, stop the old instance first
echo  (Task Manager ^> node.exe). Starting in 2 seconds ...
timeout /t 2 /nobreak >nul
:startnow
echo.
echo  Starting LocalHub ... browser will open http://localhost:5217
echo  Phone: join the same WiFi, then scan the QR from the web UI.
echo  Close this window to stop the server.
echo  (First run: click Allow on the firewall popup, or run setup-firewall.bat)
echo.
start /min cmd /c "timeout /t 3 /nobreak >nul & start \"\" http://localhost:5217"
"%NODE_EXE%" server/index.js

echo.
echo  [LocalHub server stopped]
pause
exit /b 0

:downloadfail
echo.
echo  [ERROR] Node download failed. Check network and run again,
echo  or install Node.js 22.5+ manually from https://nodejs.org
pause
exit /b 1
