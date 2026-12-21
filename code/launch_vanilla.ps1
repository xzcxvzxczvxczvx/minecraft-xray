# Auth-free vanilla Minecraft launcher for prism testing. Downloads a 1.21.x
# client + libraries + natives + asset index from Mojang's PUBLIC manifest (no
# login, no account, nothing of the user's touched) and launches it offline with
# a dummy session so we have a live client/player to inject into.
#
# Usage: launch_vanilla.ps1 [-VerId 1.21.x] [-Java <java.exe>] [-DownloadAssets]
param(
    [string]$VerId = "",
    [string]$Root  = "C:\Users\user\prism\mc",
    [string]$Java  = "C:\Users\user\.lunarclient\jre\56e53accb20696f802d92bd011174126b5e3154e\zulu21.30.15-ca-jre21.0.1-win_x64\bin\java.exe",
    [string]$QuickServer = "",
    [string]$EmitCmd = "",
    [switch]$DownloadAssets
)
$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'
New-Item -ItemType Directory -Force -Path $Root,"$Root\libraries","$Root\natives","$Root\assets\indexes","$Root\assets\objects" | Out-Null

# 1) resolve version -> version json
$man = Invoke-RestMethod 'https://launchermeta.mojang.com/mc/game/version_manifest_v2.json'
$ver = if ($VerId) { $man.versions | Where-Object id -eq $VerId | Select-Object -First 1 }
       else { $man.versions | Where-Object { $_.id -match '^1\.21' -and $_.type -eq 'release' } | Select-Object -First 1 }
if (-not $ver) { throw "version not found" }
$VerId = $ver.id
Write-Output "[mc] version $VerId"
$vj = Invoke-RestMethod $ver.url

# 2) client.jar
$clientJar = "$Root\$VerId.jar"
if (-not (Test-Path $clientJar)) { Invoke-WebRequest $vj.downloads.client.url -OutFile $clientJar }
Write-Output ("[mc] client.jar " + [math]::Round((Get-Item $clientJar).Length/1MB,1) + " MB")

# 3) libraries (+ extract windows natives). Honors per-lib os rules.
function RuleAllows($lib) {
    if (-not $lib.rules) { return $true }
    $allow = $false
    foreach ($r in $lib.rules) {
        $applies = $true
        if ($r.os -and $r.os.name -and $r.os.name -ne 'windows') { $applies = $false }
        if ($applies) { $allow = ($r.action -eq 'allow') }
    }
    return $allow
}
$cp = @($clientJar)
foreach ($lib in $vj.libraries) {
    if (-not (RuleAllows $lib)) { continue }
    $art = $lib.downloads.artifact
    if ($art -and $art.path) {
        $dst = Join-Path "$Root\libraries" $art.path
        New-Item -ItemType Directory -Force -Path (Split-Path $dst) | Out-Null
        if (-not (Test-Path $dst)) { Invoke-WebRequest $art.url -OutFile $dst }
        $cp += $dst
        if ($art.path -match 'natives-windows') {
            try { Add-Type -A System.IO.Compression.FileSystem
                  $zip=[IO.Compression.ZipFile]::OpenRead($dst)
                  foreach($e in $zip.Entries){ if($e.Name -match '\.dll$'){ [IO.Compression.ZipFileExtensions]::ExtractToFile($e,"$Root\natives\$($e.Name)",$true) } }
                  $zip.Dispose() } catch {}
        }
    }
}
Write-Output "[mc] libraries: $($cp.Count - 1)"

# 4) asset index (objects optional -- game still starts without them, just no textures)
$ai = $vj.assetIndex
$idxFile = "$Root\assets\indexes\$($ai.id).json"
if (-not (Test-Path $idxFile)) { Invoke-WebRequest $ai.url -OutFile $idxFile }
if ($DownloadAssets) {
    $idx = Get-Content $idxFile -Raw | ConvertFrom-Json
    $objs = $idx.objects.PSObject.Properties
    Write-Output "[mc] downloading $($objs.Count) asset objects..."
    foreach ($o in $objs) {
        $h = $o.Value.hash; $sub = $h.Substring(0,2)
        $dst = "$Root\assets\objects\$sub\$h"
        if (-not (Test-Path $dst)) {
            New-Item -ItemType Directory -Force -Path (Split-Path $dst) | Out-Null
            Invoke-WebRequest "https://resources.download.minecraft.net/$sub/$h" -OutFile $dst
        }
    }
}

# 5) launch offline with a dummy session (no auth, singleplayer works)
$cpStr = $cp -join ';'
$uuid = '00000000000000000000000000000001'
$args = @(
  "-Djava.library.path=$Root\natives",
  "-cp", $cpStr,
  $vj.mainClass,
  "--username","PrismDev",
  "--version",$VerId,
  "--gameDir",$Root,
  "--assetsDir","$Root\assets",
  "--assetIndex",$ai.id,
  "--uuid",$uuid,
  "--accessToken","0",
  "--userType","legacy",
  "--versionType","release"
)
if ($QuickServer) { $args += @("--quickPlayMultiplayer", $QuickServer) }

# EmitCmd mode: instead of launching here (where a scheduled-task job would kill
# the child), write a .cmd that `start`s java DIRECTLY -- run via console_run so the
# client lands detached in session 1 (the same pattern that keeps the server alive).
if ($EmitCmd) {
    $q = ($args | ForEach-Object { '"' + $_ + '"' }) -join ' '
    $line = 'start "mcclient" /d "' + $Root + '" "' + $Java + '" ' + $q
    "@echo off`r`n$line`r`n" | Set-Content -Path $EmitCmd -Encoding ASCII
    Write-Output "[mc] emitted launch cmd -> $EmitCmd"
    return
}
Write-Output "[mc] launching $VerId offline (PrismDev)..."
$p = Start-Process -FilePath $Java -ArgumentList $args -PassThru `
       -RedirectStandardOutput "$Root\stdout.log" -RedirectStandardError "$Root\stderr.log" `
       -WorkingDirectory $Root
Write-Output ("[mc] launched pid=" + $p.Id + " (this is the javaw/java to inject into)")
