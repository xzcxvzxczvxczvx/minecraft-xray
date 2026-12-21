# Download a Modrinth mod (matching MC version + fabric) into the Fabric client's mods folder.
param(
  [string]$Slug = "x-to-xray",
  [string]$Mc   = "1.21.8",
  [string]$Mods = "C:\Users\user\prism\mc\mods"
)
$ErrorActionPreference='Stop'; $ProgressPreference='SilentlyContinue'
New-Item -ItemType Directory -Force -Path $Mods | Out-Null
$q  = [uri]::EscapeDataString('["' + $Mc + '"]')
$ld = [uri]::EscapeDataString('["fabric"]')
$v  = Invoke-RestMethod "https://api.modrinth.com/v2/project/$Slug/version?game_versions=$q&loaders=$ld"
if (-not $v -or $v.Count -eq 0) { throw "no $Slug version for $Mc/fabric" }
$ver = $v[0]
$f = $ver.files | Where-Object { $_.primary } | Select-Object -First 1
if (-not $f) { $f = $ver.files[0] }
$dst = Join-Path $Mods $f.filename
if (-not (Test-Path $dst)) { Invoke-WebRequest $f.url -OutFile $dst }
Write-Output "[mod] $Slug -> $($f.filename)"
# report required dependencies (so we can pull them too)
foreach ($d in $ver.dependencies) {
  if ($d.dependency_type -eq 'required') { Write-Output "[mod]   requires: $($d.project_id)" }
}
Write-Output "[mod] mods now:"
Get-ChildItem $Mods | ForEach-Object { Write-Output ("  " + $_.Name) }
