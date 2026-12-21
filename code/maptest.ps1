# Headless test for the Mojang mapping parser (no game/injection needed).
param([string]$Dir = "C:\Users\user\prism")
$ErrorActionPreference = 'Stop'
$jdk = 'C:\Program Files\Eclipse Adoptium\jdk-17.0.18.8-hotspot\bin'
Set-Location $Dir
& "$jdk\javac.exe" -d maptest prism\MojangMappings.java MapTest.java
if ($LASTEXITCODE -ne 0) { Write-Output 'MAPTEST FAIL (compile)'; exit 1 }
& "$jdk\java.exe" -cp maptest MapTest
