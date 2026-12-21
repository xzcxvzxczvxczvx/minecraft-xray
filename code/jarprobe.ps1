# Headless: validate the vanilla read path against the real obfuscated client.jar.
param([string]$Dir = "C:\Users\user\prism")
$ErrorActionPreference = 'Stop'
$jdk  = 'C:\Program Files\Eclipse Adoptium\jdk-17.0.18.8-hotspot\bin'                      # javac (17 ok)
$java21 = 'C:\Users\user\.lunarclient\jre\56e53accb20696f802d92bd011174126b5e3154e\zulu21.30.15-ca-jre21.0.1-win_x64\bin\java.exe'  # client.jar is Java 21 bytecode
Set-Location $Dir
& "$jdk\javac.exe" --release 17 -d jarprobe prism\MojangMappings.java JarProbe.java
if ($LASTEXITCODE -ne 0) { Write-Output 'JARPROBE FAIL (compile)'; exit 1 }
$client = Get-ChildItem "$Dir\mc" -Filter '1.21*.jar' | Select-Object -First 1
& $java21 -cp jarprobe JarProbe "$Dir\client_1_21.txt" $client.FullName "$Dir\mc\libraries"
