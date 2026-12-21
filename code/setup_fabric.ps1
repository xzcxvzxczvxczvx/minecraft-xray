# Set up Fabric loader + Baritone on top of an already-downloaded vanilla MC (from
# launch_vanilla.ps1). Pulls Fabric's loader libraries by maven coord, drops Fabric API
# + Baritone into mods/, and emits a Fabric launch .cmd (KnotClient main class, vanilla
# classpath + fabric libs). Offline/auth-free, same pattern as launch_vanilla.ps1.
param(
  [string]$Mc      = "1.21.8",
  [string]$Loader  = "0.19.3",
  [string]$Root    = "C:\Users\user\prism\mc",
  [string]$Java    = "C:\Users\user\.lunarclient\jre\56e53accb20696f802d92bd011174126b5e3154e\zulu21.30.15-ca-jre21.0.1-win_x64\bin\java.exe",
  [string]$VanillaCmd = "C:\Users\user\prism\mc\launch_vanilla_1218.cmd",
  [string]$BaritoneUrl = "https://github.com/cabaletta/baritone/releases/download/v1.15.0/baritone-standalone-fabric-1.15.0.jar",
  [string]$QuickServer = ""
)
$ErrorActionPreference='Stop'; $ProgressPreference='SilentlyContinue'
$fabLib = "$Root\fabric-libraries"; $mods = "$Root\mods"
New-Item -ItemType Directory -Force -Path $fabLib,$mods | Out-Null

# 1) Fabric loader profile -> mainClass + libraries (maven coords)
$prof = Invoke-RestMethod "https://meta.fabricmc.net/v2/versions/loader/$Mc/$Loader/profile/json"
$mainClass = $prof.mainClass
$fcp = @()
foreach ($lib in $prof.libraries) {
  $parts = ($lib.name) -split ':'
  $g = $parts[0] -replace '\.','/'; $a = $parts[1]; $v = $parts[2]
  $rel = "$g/$a/$v/$a-$v.jar"
  $dst = Join-Path $fabLib ("$a-$v.jar")
  if (-not (Test-Path $dst)) { Invoke-WebRequest (($lib.url).TrimEnd('/') + '/' + $rel) -OutFile $dst }
  $fcp += $dst
}
Write-Output "[fabric] mainClass=$mainClass libs=$($fcp.Count)"

# 2) Fabric API (mod) via Modrinth, matching the MC version
try {
  $q = [uri]::EscapeDataString('["' + $Mc + '"]'); $ld = [uri]::EscapeDataString('["fabric"]')
  $fa = Invoke-RestMethod "https://api.modrinth.com/v2/project/fabric-api/version?game_versions=$q&loaders=$ld"
  $faFile = $fa[0].files | Where-Object { $_.primary } | Select-Object -First 1
  if (-not $faFile) { $faFile = $fa[0].files[0] }
  $faDst = Join-Path $mods $faFile.filename
  if (-not (Test-Path $faDst)) { Invoke-WebRequest $faFile.url -OutFile $faDst }
  Write-Output "[fabric] api -> $($faFile.filename)"
} catch { Write-Output "[fabric] API FAIL: $_" }

# 3) Baritone mod
$brDst = Join-Path $mods (Split-Path $BaritoneUrl -Leaf)
if (-not (Test-Path $brDst)) { Invoke-WebRequest $BaritoneUrl -OutFile $brDst }
Write-Output "[fabric] baritone -> $(Split-Path $BaritoneUrl -Leaf)"

# 4) build the fabric launch cmd from the vanilla one: reuse its -cp, append fabric libs,
#    swap mainClass to KnotClient. Pull the -cp value out of the emitted vanilla .cmd.
$van = Get-Content $VanillaCmd -Raw
if ($van -notmatch '"-cp"\s+"([^"]+)"') { throw "could not find -cp in $VanillaCmd" }
$vanCp = $matches[1]
$assetIdx = if ($van -match '--assetIndex"\s+"([^"]+)"') { $matches[1] } else { "26" }
# Fabric ships its own (newer) ASM; the vanilla libs also include ASM -> Fabric aborts on the
# duplicate. Drop the vanilla ASM entries so only Fabric's remain.
$vanEntries = ($vanCp -split ';') | Where-Object { $_ -notmatch '[/\\]org[/\\]ow2[/\\]asm[/\\]' }
$fullCp = ($vanEntries -join ';') + ';' + ($fcp -join ';')
$uuid='00000000000000000000000000000001'
$args = @(
  "-Djava.library.path=$Root\natives",
  "-cp", $fullCp, $mainClass,
  "--username","PrismDev","--version","fabric-$Mc","--gameDir",$Root,
  "--assetsDir","$Root\assets","--assetIndex",$assetIdx,
  "--uuid",$uuid,"--accessToken","0","--userType","legacy","--versionType","release"
)
if ($QuickServer) { $args += @("--quickPlayMultiplayer",$QuickServer) }
# The full classpath blows past cmd.exe's 8191-char limit -> use a Java @argfile (no length cap).
# Forward slashes throughout to dodge the argfile's backslash-escaping rules.
$argFile = "$Root\fabric_args.txt"
$argLines = $args | ForEach-Object { $_ -replace '\\','/' }
$argLines -join "`r`n" | Set-Content -Path $argFile -Encoding ASCII

$line = 'start "mcfabric" /d "' + $Root + '" "' + $Java + '" "@' + $argFile + '"'
"@echo off`r`n$line`r`n" | Set-Content -Path "$Root\launch_fabric.cmd" -Encoding ASCII
Write-Output "[fabric] emitted -> $Root\launch_fabric.cmd (@argfile)"

# synchronous test cmd (no `start`, redirect) for headless verification
$syncLine = '"' + $Java + '" "@' + $argFile + '" > "' + $Root + '\fabric_console.log" 2>&1'
"@echo off`r`ncd /d `"$Root`"`r`n$syncLine`r`n" | Set-Content -Path "$Root\test_fabric.cmd" -Encoding ASCII
Write-Output "[fabric] emitted -> $Root\test_fabric.cmd"
