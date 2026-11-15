@echo off
REM ============================================================
REM  MiaoYue cloud services - 3 pieces, all on this PC:
REM    1) OCR service    0.0.0.0:8770  (local GPU)
REM    2) Ollama Sakura  0.0.0.0:11434 (local LLM)
REM    3) SSH tunnel     VPS:18770 -> 127.0.0.1:8770
REM
REM  Scenario A - short trip, PC ON, phone on mobile data:
REM    all 3 are needed. Phone -> VPS(9443) -> tunnel -> this PC's OCR.
REM    Translation falls back to VPS-gw (DeepSeek) automatically.
REM  Scenario B - long trip, PC OFF:
REM    nothing here is needed. OCR degrades to on-device ML Kit,
REM    translation goes to VPS-gw (runs on the VPS, PC-independent).
REM
REM  Double-click after a PC reboot / session restart. PC must stay awake.
REM ============================================================
setlocal

set "PROJ=C:\Users\17003\.zcode\workspace\default\comic_reader"
set "PY=C:\Users\17003\.zcode\workspace\default\colorize_cd\venv\Scripts\python.exe"
set "OLLAMA_EXE=C:\Users\17003\ollama-portable\ollama.exe"
set "OLLAMA_DIR=C:\Users\17003\ollama-portable"
set "OLLAMA_MODELS=C:\Users\17003\.ollama\models"
set "SSH_EXE=C:\windows\System32\OpenSSH\ssh.exe"
set "SSH_KEY=%USERPROFILE%\.ssh\id_ed25519"
set "VPS=root@198.44.55.219"
set "GW_OCR=https://198-44-55-219.nip.io:9443/ocr"
set "PWSH=C:\Program Files\PowerShell\7\pwsh.exe"
if not exist "%PWSH%" set "PWSH=pwsh"

echo [1/3] Cloud OCR on 0.0.0.0:8770
netstat -ano | findstr ":8770 " | findstr LISTENING >nul
if errorlevel 1 (
  echo     starting ...
  start "MiaoYue OCR 8770" /MIN "%PY%" "%PROJ%\tools\manga_ocr_server.py" --port 8770
) else (
  echo     already listening, skipped
)

echo [2/3] Ollama Sakura on 0.0.0.0:11434
netstat -ano | findstr ":11434 " | findstr LISTENING >nul
if errorlevel 1 (
  echo     starting ...
  set "HTTP_PROXY="
  set "HTTPS_PROXY="
  set "http_proxy="
  set "https_proxy="
  set "NO_PROXY=127.0.0.1,localhost"
  set "no_proxy=127.0.0.1,localhost"
  set "OLLAMA_HOST=0.0.0.0:11434"
  set "OLLAMA_KEEP_ALIVE=-1"
  set "CUDA_VISIBLE_DEVICES=0"
  REM Without KEEP_ALIVE the model is unloaded after 5 min idle and the next
  REM page waits ~13 s. If VRAM is busy when serve starts, Ollama may cache
  REM "no GPU" and run on CPU - 80 s for a short reply, size_vram = 0.
  cd /d "%OLLAMA_DIR%"
  start "MiaoYue LLM 11434" /MIN "%OLLAMA_EXE%" serve
) else (
  echo     already listening, skipped
)

echo.
echo Waiting 25s for the OCR model to load ...
timeout /t 25 /nobreak >nul

echo --- warm up Sakura into VRAM (keep_alive=-1) ---
echo {"model":"sakura-7b","messages":[{"role":"user","content":"hi"}],"stream":false,"keep_alive":-1,"options":{"num_predict":8}} | curl -s -m 90 -H "Content-Type: application/json" -d @- http://127.0.0.1:11434/api/chat >nul
echo --- LLM /api/ps : size_vram must be nonzero, else it fell back to CPU ---
curl -s -m 8 http://127.0.0.1:11434/api/ps

echo [3/3] Cloud guard - layered self-check and repair
REM The old guard only checked public /ocr for 200, so an upstream 404 or a
REM dead local service looked like "tunnel down" and killed good ssh links.
"%PWSH%" -NoProfile -ExecutionPolicy Bypass -File "%PROJ%\tools\ocr_cloud_guard.ps1" -Once

echo.
echo --- OCR /health ---
curl -s -m 8 http://127.0.0.1:8770/health
echo.
echo --- LLM /api/tags ---
curl -s -m 8 http://127.0.0.1:11434/api/tags
echo.
echo --- Outside OCR via VPS ---
curl -s -k -f -o NUL --max-time 20 "%GW_OCR%"
if errorlevel 1 (echo     FAILED - outside OCR will fall back to on-device ML Kit) else (echo     OK 200)
echo.
echo [4/4] Guard is managed by scheduled task MiaoYue-OCR-CloudGuard
REM No resident pwsh: a long-running one gets killed with Ctrl+C (0xC000013A).
REM The scheduled task runs a short -Once check every 2 minutes instead.
"%PWSH%" -NoProfile -ExecutionPolicy Bypass -Command "Start-ScheduledTask -TaskName 'MiaoYue-OCR-CloudGuard'"

echo.
echo Done. Scheduled task runs a short self-check every 2 minutes.
echo   at home : http://192.168.31.83:8770/ocr + HomeSakura 11434
echo   outside : https://198-44-55-219.nip.io:9443/ocr + VPS-gw
echo   guard log: %PROJ%\out\ocr_cloud_guard.log
pause
