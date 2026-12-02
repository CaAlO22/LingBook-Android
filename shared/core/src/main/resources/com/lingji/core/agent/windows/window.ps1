Add-Type -AssemblyName UIAutomationClient
Add-Type -AssemblyName UIAutomationTypes
Add-Type -TypeDefinition @'
using System;
using System.Runtime.InteropServices;
public class LingjiWin {
    [StructLayout(LayoutKind.Sequential)]
    public struct RECT { public int Left; public int Top; public int Right; public int Bottom; }
    [DllImport("user32.dll")] public static extern IntPtr GetForegroundWindow();
    [DllImport("user32.dll")] public static extern bool GetWindowRect(IntPtr hWnd, out RECT lpRect);
    [DllImport("user32.dll")] public static extern uint GetWindowThreadProcessId(IntPtr hWnd, out uint pid);
}
'@
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
try {
    $h = [LingjiWin]::GetForegroundWindow()
    if ($h -eq [IntPtr]::Zero) { '{"ok":false,"error":"no-foreground-window"}'; exit 0 }
    $pidVal = 0
    [void][LingjiWin]::GetWindowThreadProcessId($h, [ref]$pidVal)
    $r = New-Object LingjiWin+RECT
    [void][LingjiWin]::GetWindowRect($h, [ref]$r)
    $el = [System.Windows.Automation.AutomationElement]::FromHandle($h)
    $title = if ($el) { $el.Current.Name } else { "" }
    $procName = ""
    try { $procName = (Get-Process -Id $pidVal -ErrorAction Stop).ProcessName } catch { }
    $obj = [ordered]@{
        ok = $true
        hwnd = $h.ToInt64()
        pid = $pidVal
        process = $procName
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
