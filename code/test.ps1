# Headless prism Phase 0 unit test. Compiles the throwaway target, launches it
# as a plain java.exe (never javaw, so the live game is untouched), injects
# prism.dll by exact PID, and asserts the JNI bridge + position read worked.
param([string]$Dir = "C:\Users\user\prism")
$ErrorActionPreference = 'Stop'
$jdk = 'C:\Program Files\Eclipse Adoptium\jdk-17.0.18.8-hotspot\bin'
Set-Location $Dir

& "$jdk\javac.exe" Target.java
if ($LASTEXITCODE -ne 0) { Write-Output 'TEST FAIL (javac)'; exit 1 }

$log = 'C:\prism_log.txt'
Remove-Item $log -ErrorAction SilentlyContinue
Remove-Item 'C:\prism_payload.txt' -ErrorAction SilentlyContinue

# launch throwaway JVM (console java.exe), grab its PID
$p = Start-Process -FilePath "$jdk\java.exe" -ArgumentList '-cp', '.', 'Target' -PassThru -WindowStyle Hidden
Start-Sleep -Seconds 2
Write-Output ("throwaway JVM pid = " + $p.Id)

# inject by exact PID -> can never hit the game's javaw.exe
& "$Dir\injector.exe" $p.Id "$Dir\prism.dll"
Start-Sleep -Seconds 2

Write-Output '--- prism_log.txt ---'
if (Test-Path $log) { Get-Content $log } else { Write-Output '(no log written)' }

$txt = if (Test-Path $log) { Get-Content $log -Raw } else { '' }
Stop-Process -Id $p.Id -Force -ErrorAction SilentlyContinue

$pf = if (Test-Path 'C:\prism_payload.txt') { Get-Content 'C:\prism_payload.txt' -Raw } else { '' }
if ($pf) { Write-Output ('payload proof:'); Write-Output $pf }

$bridge   = $txt -match 'bridge OK'
$pos      = $txt -match 'Target position'
$payload  = ($txt -match 'executed in-process')
$boot     = $pf -match 'prism\.Client OK'
# resolver read the position through the platform-agnostic test profile:
$resolver = ($pf -match 'profile=test') -and ($pf -match 'pos X=102')
Write-Output ("--- assertions ---  bridge=$bridge  pos=$pos  payload=$payload  bootstrap=$boot  resolver=$resolver")
if ($bridge -and $pos -and $payload -and $boot -and $resolver) { Write-Output 'TEST PASS' } else { Write-Output 'TEST FAIL' }
