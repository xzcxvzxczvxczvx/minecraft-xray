# Robust parallel Minecraft asset downloader (PowerShell 5 runspaces). Tolerant:
# skips failures, resumable (skips existing). Reads the asset index already in
# mc/assets/indexes and pulls objects from the public CDN. No auth.
param([string]$Root = "C:\Users\user\prism\mc", [int]$Threads = 24)
$ErrorActionPreference = 'Stop'
$idxFile = (Get-ChildItem "$Root\assets\indexes\*.json" | Select-Object -First 1).FullName
$idx = Get-Content $idxFile -Raw | ConvertFrom-Json
$objsRoot = "$Root\assets\objects"
New-Item -ItemType Directory -Force -Path $objsRoot | Out-Null

# build work list of unique hashes
$work = @{}
foreach ($p in $idx.objects.PSObject.Properties) { $work[$p.Value.hash] = $true }
$hashes = @($work.Keys)
Write-Output "[assets] $($hashes.Count) unique objects to fetch (threads=$Threads)"

$pool = [RunspaceFactory]::CreateRunspacePool(1, $Threads); $pool.Open()
$jobs = New-Object System.Collections.ArrayList
$script = {
    param($h, $objsRoot)
    $sub = $h.Substring(0,2); $dir = Join-Path $objsRoot $sub; $dst = Join-Path $dir $h
    if (Test-Path $dst) { return }
    try {
        [void][System.IO.Directory]::CreateDirectory($dir)
        (New-Object System.Net.WebClient).DownloadFile("https://resources.download.minecraft.net/$sub/$h", $dst)
    } catch {}
}
foreach ($h in $hashes) {
    $ps = [PowerShell]::Create(); $ps.RunspacePool = $pool
    [void]$ps.AddScript($script).AddArgument($h).AddArgument($objsRoot)
    [void]$jobs.Add([pscustomobject]@{ PS = $ps; Handle = $ps.BeginInvoke() })
}
# wait, reporting progress
do {
    Start-Sleep 3
    $done = ($jobs | Where-Object { $_.Handle.IsCompleted }).Count
    $have = (Get-ChildItem $objsRoot -Recurse -File -ErrorAction SilentlyContinue).Count
    Write-Output "[assets] $done/$($jobs.Count) tasks done, $have files on disk"
} while ($done -lt $jobs.Count)
foreach ($j in $jobs) { $j.PS.EndInvoke($j.Handle); $j.PS.Dispose() }
$pool.Close()
$final = (Get-ChildItem $objsRoot -Recurse -File -ErrorAction SilentlyContinue).Count
Write-Output "[assets] DONE: $final files"
