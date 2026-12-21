@echo off
REM prism Phase 0 build (run on the dev/test box; needs g++ + a JDK for jni.h).
setlocal
set JDK=C:\Program Files\Eclipse Adoptium\jdk-17.0.18.8-hotspot
if not exist "%JDK%\include\jni.h" echo WARNING: jni.h not at %JDK%\include & echo set JDK= to your JDK

echo [build] prism.dll
g++ -shared -O2 -o prism.dll prism.cpp ^
    -I"%JDK%\include" -I"%JDK%\include\win32" ^
    -static -static-libgcc -static-libstdc++ -Wl,--kill-at
if errorlevel 1 (echo [build] prism.dll FAILED & exit /b 1)

echo [build] injector.exe
g++ -O2 -municode -o injector.exe injector.cpp ^
    -static -static-libgcc -static-libstdc++
if errorlevel 1 (echo [build] injector.exe FAILED & exit /b 1)

echo [build] Payload.class (bootstrap)
"%JDK%\bin\javac.exe" Payload.java
if errorlevel 1 (echo [build] Payload.java FAILED & exit /b 1)

echo [build] prism client framework -^> payload\
"%JDK%\bin\javac.exe" -d payload prism\*.java
if errorlevel 1 (echo [build] prism framework FAILED & exit /b 1)

echo [build] done: prism.dll + injector.exe + Payload.class + payload\prism\*.class
