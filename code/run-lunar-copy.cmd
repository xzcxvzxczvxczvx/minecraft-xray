@echo off
REM Double-click this. It re-launches the Lunar copy script ELEVATED (UAC prompt),
REM so it has admin rights to read the other profile and write user's.
REM When UAC asks, approve as / enter the user (admin) credentials.
echo Requesting administrator rights to copy Lunar login into user...
powershell -ExecutionPolicy Bypass -Command "Start-Process powershell -Verb RunAs -ArgumentList '-NoProfile','-ExecutionPolicy','Bypass','-NoExit','-File','C:\Users\user\Downloads\copy-lunar-to-user.ps1'"
