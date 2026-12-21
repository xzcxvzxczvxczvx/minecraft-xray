@echo off
REM build prism.dll under a fresh name (old ones lock while injected). %1 = output dll name
setlocal
set OUT=%1
if "%OUT%"=="" set OUT=prism_v2.dll
set JDK=C:\Program Files\Eclipse Adoptium\jdk-17.0.18.8-hotspot
g++ -shared -O2 -o %OUT% prism.cpp -I"%JDK%\include" -I"%JDK%\include\win32" -static -static-libgcc -static-libstdc++ -Wl,--kill-at
if errorlevel 1 (echo BUILD FAILED & exit /b 1)
echo built %OUT%
