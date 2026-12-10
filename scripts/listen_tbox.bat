@echo off
setlocal
REM Stream live Tbox CarLife MEDIA audio (AirPlay, YouTube, BT music, etc.) to Windows speakers.
REM Usage: scripts\listen_tbox.bat <box-ip>:5555
REM Requires: adb, ffplay (ffmpeg) in PATH. Run in cmd.exe (NOT PowerShell 5.1 pipe).

set "SERIAL=%~1"
set "ADB_OPT="
if not "%SERIAL%"=="" set "ADB_OPT=-s %SERIAL%"

where adb >nul 2>&1 || (echo adb not found in PATH & exit /b 1)
where ffplay >nul 2>&1 || (echo ffplay not found in PATH ^(winget install Gyan.FFmpeg^) & exit /b 1)

adb %ADB_OPT% shell "su -c 'pkill -f \"[o]rg.carlife.hulab.AudioTap\" 2>/dev/null || true'" >nul 2>&1
echo Listening to Tbox MEDIA audio (48 kHz stereo PCM -^> ffplay). Press Ctrl+C to stop.
adb %ADB_OPT% exec-out "su -c 'CLASSPATH=/data/adb/carlife/carlife-md-api28.jar exec app_process /system/bin org.carlife.hulab.AudioTap 2>/dev/null'" | ffplay -f s16le -ar 48000 -ch_layout stereo -nodisp -loglevel warning -
adb %ADB_OPT% shell "su -c 'pkill -f \"[o]rg.carlife.hulab.AudioTap\" 2>/dev/null || true'" >nul 2>&1
