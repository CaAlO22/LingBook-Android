Add-Type -AssemblyName UIAutomationClient
Add-Type -AssemblyName UIAutomationTypes
Add-Type -TypeDefinition @'
using System;
using System.Runtime.InteropServices;
public class LingjiWin2 {
    [StructLayout(LayoutKind.Sequential)]
    public struct RECT { public int Left; public int Top; public int Right; public int Bottom; }
    [DllImport("user32.dll")] public static extern IntPtr GetForegroundWindow();
    [DllImport("user32.dll")] public static extern bool GetWindowRect(IntPtr hWnd, out RECT lpRect);
    [DllImport("user32.dll")] public static extern uint GetWindowThreadProcessId(IntPtr hWnd, out uint pid);
}
'@
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$maxElements = 80
$maxTexts = 60
try {
    $h = [LingjiWin2]::GetForegroundWindow()
    if ($h -eq [IntPtr]::Zero) { '{"ok":false,"error":"no-foreground-window"}'; exit 0 }
    $pidVal = 0
    [void][LingjiWin2]::GetWindowThreadProcessId($h, [ref]$pidVal)
    $r = New-Object LingjiWin2+RECT
    [void][LingjiWin2]::GetWindowRect($h, [ref]$r)
    $win = [System.Windows.Automation.AutomationElement]::FromHandle($h)
    if (-not $win) { '{"ok":false,"error":"uia-from-handle-failed"}'; exit 0 }
    $procName = ""
    try { $procName = (Get-Process -Id $pidVal -ErrorAction Stop).ProcessName } catch { }
    $all = $win.FindAll([System.Windows.Automation.TreeScope]::Descendants,
        [System.Windows.Automation.Condition]::TrueCondition)
    $elements = New-Object System.Collections.ArrayList
    $texts = New-Object System.Collections.ArrayList
    $seenText = @{}
    $interactiveTypes = @('Button','Edit','CheckBox','RadioButton','ComboBox','ListItem','MenuItem',
        'TabItem','Slider','Hyperlink','SplitButton','TreeItem','DataItem','Document')
    foreach ($d in $all) {
        if ($elements.Count -ge $maxElements -and $texts.Count -ge $maxTexts) { break }
        try {
            $rect = $d.Current.BoundingRectangle
            if ($rect.IsEmpty -or $rect.Width -le 0 -or $rect.Height -le 0) { continue }
            $typeName = $d.Current.ControlType.ProgrammaticName
            if ($typeName) { $typeName = $typeName.Replace('ControlType.', '') }
            $name = $d.Current.Name
            if ($null -eq $name) { $name = "" }
            if ($name.Length -gt 500) { $name = $name.Substring(0, 500) }
            $editable = $false
            $checkable = $false
            $checked = $false
            try {
                $vp = $d.GetCurrentPattern([System.Windows.Automation.ValuePattern]::Pattern)
                if ($vp -and -not $vp.Current.IsReadOnly) { $editable = $true }
            } catch { }
            try {
                $tp = $d.GetCurrentPattern([System.Windows.Automation.TogglePattern]::Pattern)
                if ($tp) { $checkable = $true; $checked = ($tp.Current.ToggleState -eq [System.Windows.Automation.ToggleState]::On) }
            } catch { }
            $interactive = $false
            if ($editable -or $checkable) { $interactive = $true }
            if ($interactiveTypes -contains $typeName) { $interactive = $true }
            if (-not $interactive) {
                foreach ($pt in @([System.Windows.Automation.InvokePattern]::Pattern,
                    [System.Windows.Automation.SelectionItemPattern]::Pattern,
                    [System.Windows.Automation.ExpandCollapsePattern]::Pattern)) {
                    try { $d.GetCurrentPattern($pt) | Out-Null; $interactive = $true } catch { }
                }
            }
            if ($interactive -and $elements.Count -lt $maxElements) {
                [void]$elements.Add([ordered]@{
                    type = $typeName
                    name = $name
                    editable = $editable
                    checkable = $checkable
                    checked = $checked
                    x = [int]$rect.X
                    y = [int]$rect.Y
                    w = [int]$rect.Width
                    h = [int]$rect.Height
                })
            } elseif (-not $interactive -and $name.Trim().Length -gt 0 -and $texts.Count -lt $maxTexts) {
                $key = $name.Trim()
                if (-not $seenText.ContainsKey($key)) {
                    $seenText[$key] = $true
                    [void]$texts.Add($key)
                }
            }
        } catch { }
    }
    $obj = [ordered]@{
        ok = $true
        hwnd = $h.ToInt64()
        pid = $pidVal
        process = $procName
        title = $win.Current.Name
        x = $r.Left
        y = $r.Top
        w = ($r.Right - $r.Left)
        h = ($r.Bottom - $r.Top)
        elements = @($elements)
        texts = @($texts)
    }
    $obj | ConvertTo-Json -Depth 6 -Compress
} catch {
    $msg = $_.Exception.Message
    @{ ok = $false; error = $msg } | ConvertTo-Json -Compress
}
