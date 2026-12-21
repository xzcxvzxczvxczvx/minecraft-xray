param([int]$Pid2 = 75616, [string]$Out = "C:\Users\user\prism\shot.png")
Add-Type @"
using System; using System.Runtime.InteropServices; using System.Text;
public class G {
  [DllImport("kernel32.dll")] public static extern IntPtr GetConsoleWindow();
  [DllImport("user32.dll")] public static extern bool ShowWindow(IntPtr h, int n);
  [DllImport("user32.dll")] public static extern bool SetForegroundWindow(IntPtr h);
  public delegate bool EnumProc(IntPtr h, IntPtr l);
  [DllImport("user32.dll")] public static extern bool EnumWindows(EnumProc cb, IntPtr l);
  [DllImport("user32.dll")] public static extern uint GetWindowThreadProcessId(IntPtr h, out uint pid);
  [DllImport("user32.dll")] public static extern bool IsWindowVisible(IntPtr h);
  [DllImport("user32.dll")] public static extern int GetWindowText(IntPtr h, StringBuilder s, int n);
  [DllImport("user32.dll")] public static extern bool GetWindowRect(IntPtr h, out RECT r);
  public struct RECT { public int L, T, R, B; }
}
"@
[G]::ShowWindow([G]::GetConsoleWindow(), 6) | Out-Null
Get-Process WindowsTerminal,conhost -ErrorAction SilentlyContinue | ForEach-Object { if($_.MainWindowHandle -ne 0){ [G]::ShowWindow($_.MainWindowHandle,6) | Out-Null } }
$found = [IntPtr]::Zero; $ftitle = ""
$cb = [G+EnumProc]{ param($h,$l)
  $p = 0; [G]::GetWindowThreadProcessId($h,[ref]$p) | Out-Null
  if ($p -eq $Pid2 -and [G]::IsWindowVisible($h)) {
    $sb = New-Object System.Text.StringBuilder 256; [G]::GetWindowText($h,$sb,256) | Out-Null
    if ($sb.Length -gt 0) { $script:found = $h; $script:ftitle = $sb.ToString() }
  }
  return $true
}
[G]::EnumWindows($cb, [IntPtr]::Zero) | Out-Null
if ($found -eq [IntPtr]::Zero) { "no visible window for pid $Pid2"; return }
[G]::ShowWindow($found, 3) | Out-Null
[G]::SetForegroundWindow($found) | Out-Null
Start-Sleep -Milliseconds 800
$r = New-Object G+RECT; [G]::GetWindowRect($found, [ref]$r) | Out-Null
Add-Type -AssemblyName System.Windows.Forms,System.Drawing
$w = $r.R - $r.L; $h = $r.B - $r.T
$bmp = New-Object System.Drawing.Bitmap($w, $h)
$g = [System.Drawing.Graphics]::FromImage($bmp); $g.CopyFromScreen($r.L, $r.T, 0, 0, $bmp.Size)
$bmp.Save($Out)
"window='$ftitle' rect=$($r.L),$($r.T) ${w}x${h}"
