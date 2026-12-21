# Auth-free local vanilla server for prism testing. Downloads the matching server
# jar from Mojang's public manifest, runs it offline-mode (no auth to join), and
# waits for world gen. The client then auto-joins via --quickPlayMultiplayer so a
# real LocalPlayer exists to read -- no GUI world creation needed.
param(
    [string]$VerId = "",
    [string]$Dir   = "C:\Users\user\prism\server",
    [string]$Java  = "C:\Users\user\.lunarclient\jre\56e53accb20696f802d92bd011174126b5e3154e\zulu21.30.15-ca-jre21.0.1-win_x64\bin\java.exe"
)
$ErrorActionPreference = 'Stop'; $ProgressPreference = 'SilentlyContinue'
New-Item -ItemType Directory -Force -Path $Dir | Out-Null

$man = Invoke-RestMethod 'https://launchermeta.mojang.com/mc/game/version_manifest_v2.json'
$ver = if ($VerId) { $man.versions | Where-Object id -eq $VerId | Select-Object -First 1 }
       else { $man.versions | Where-Object { $_.id -match '^1\.21' -and $_.type -eq 'release' } | Select-Object -First 1 }
$VerId = $ver.id
$vj = Invoke-RestMethod $ver.url
$jar = "$Dir\server.jar"
if (-not (Test-Path $jar)) { Invoke-WebRequest $vj.downloads.server.url -OutFile $jar }
Write-Output "[srv] $VerId server.jar $([math]::Round((Get-Item $jar).Length/1MB,1)) MB"

Set-Content "$Dir\eula.txt" "eula=true"
@"
online-mode=false
spawn-protection=0
view-distance=6
simulation-distance=6
gamemode=creative
level-type=minecraft\:flat
motd=prism-test
"@ | Set-Content "$Dir\server.properties"

# run server, capture output; wait for "Done"
Start-Process -FilePath $Java -ArgumentList '-Xmx2G','-jar',$jar,'nogui' `
    -WorkingDirectory $Dir -RedirectStandardOutput "$Dir\srv_out.log" -RedirectStandardError "$Dir\srv_err.log" -PassThru | Out-Null
Write-Output "[srv] starting, waiting for world gen..."
$ok = $false
for ($i = 0; $i -lt 60; $i++) {
    Start-Sleep 2
    if ((Test-Path "$Dir\srv_out.log") -and (Select-String -Path "$Dir\srv_out.log" -Pattern 'Done \(' -Quiet)) { $ok = $true; break }
}
if ($ok) { Write-Output "[srv] READY (Done)" } else { Write-Output "[srv] not ready yet; tail:" }
Get-Content "$Dir\srv_out.log" -Tail 4 -ErrorAction SilentlyContinue
