param([Parameter(Mandatory=$true)][string]$Cmd,[int]$TimeoutSec=180)
# Like fp/console_run.ps1 but with a PRISM-OWNED task name so it never collides
# with the fp captcha collector's fp_console_job. Runs $Cmd in the interactive
# desktop session (session 1) so the Minecraft client gets a real GPU/desktop.
$dir = "C:\Users\user\prism"
$job = Join-Path $dir "prism_job.cmd"
$out = Join-Path $dir "prism_job.out"
$tn  = "prism_console_job"
Remove-Item $out -ErrorAction SilentlyContinue
@"
@echo off
cd /d $dir
$Cmd > "$out" 2>&1
echo __FPDONE__>> "$out"
"@ | Set-Content -Path $job -Encoding ASCII
schtasks /delete /tn $tn /f *> $null
$null = schtasks /create /tn $tn /sc once /st 00:00 /tr $job /ru user /it /f 2>&1
if ($LASTEXITCODE -ne 0) { Write-Output "CREATE_FAILED rc=$LASTEXITCODE"; exit 2 }
$null = schtasks /run /tn $tn 2>&1
$deadline = (Get-Date).AddSeconds($TimeoutSec)
do {
  Start-Sleep -Seconds 2
  $done = (Test-Path $out) -and (Select-String -Path $out -Pattern '__FPDONE__' -Quiet)
} while (-not $done -and (Get-Date) -lt $deadline)
if (Test-Path $out) { (Get-Content $out -Raw) -replace '__FPDONE__','' }
else { Write-Output "NO_OUTPUT (task did not run in session 1)" }
schtasks /delete /tn $tn /f *> $null
