Add-Type -AssemblyName UIAutomationClient
Add-Type -AssemblyName UIAutomationTypes
Add-Type -TypeDefinition @'
using System;
using System.Runtime.InteropServices;
public class LingjiFocus {
    [StructLayout(LayoutKind.Sequential)]
    public struct RECT { public int Left; public int Top; public int Right; public int Bottom; }
    [DllImport("user32.dll")] public static extern bool GetWindowRect(IntPtr hWnd, out RECT lpRect);
    [DllImport("user32.dll")] public static extern uint GetWindowThreadProcessId(IntPtr hWnd, out uint pid);
    [DllImport("user32.dll")] public static extern bool ShowWindow(IntPtr hWnd, int nCmdShow);
    [DllImport("user32.dll")] public static extern bool SetForegroundWindow(IntPtr hWnd);
    [DllImport("user32.dll")] public static extern void SwitchToThisWindow(IntPtr hWnd, bool fAltTab);
    [DllImport("user32.dll")] public static extern bool SetWindowPos(IntPtr hWnd, IntPtr hWndInsertAfter, int X, int Y, int cx, int cy, uint uFlags);
}
'@
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
try {
    $p = Get-Process chrome -ErrorAction SilentlyContinue |
        Where-Object { $_.MainWindowHandle -ne 0 -and $_.MainWindowTitle -ne "" } |
        Sort-Object StartTime -Descending |
        Select-Object -First 1
    if (-not $p) { '{"ok":false,"error":"no-chrome-window"}'; exit 0 }
    $h = $p.MainWindowHandle
    [void][LingjiFocus]::ShowWindow($h, 9)
    [LingjiFocus]::SwitchToThisWindow($h, $true)
    [void][LingjiFocus]::SetWindowPos($h, [IntPtr]::Zero, 0, 0, 0, 0, 0x0043)
    [void][LingjiFocus]::SetForegroundWindow($h)
    try { $wshell = New-Object -ComObject WScript.Shell; [void]$wshell.AppActivate($p.Id) } catch { }
    Start-Sleep -Milliseconds 400
    $pidVal = 0
    [void][LingjiFocus]::GetWindowThreadProcessId($h, [ref]$pidVal)
    $r = New-Object LingjiFocus+RECT
    [void][LingjiFocus]::GetWindowRect($h, [ref]$r)
    $el = [System.Windows.Automation.AutomationElement]::FromHandle($h)
    $title = if ($el) { $el.Current.Name } else { $p.MainWindowTitle }
    $obj = [ordered]@{
        ok = $true
        hwnd = $h.ToInt64()
        pid = $pidVal
        process = "chrome"
        title = $title
        x = $r.Left
        y = $r.Top
        w = ($r.Right - $r.Left)
        h = ($r.Bottom - $r.Top)
    }
    $obj | ConvertTo-Json -Compress
} catch {
    $msg = $_.Exception.Message
    @{ ok = $false; error = $msg } | ConvertTo-Json -Compress
}
