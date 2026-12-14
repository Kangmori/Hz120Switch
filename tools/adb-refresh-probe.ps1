#requires -Version 5.1
<#
Refresh-rate probe over ADB (read-only unless -Action applies something).

Typical use:
  .\adb-refresh-probe.ps1                      # read current state
  .\adb-refresh-probe.ps1 -Action probe        # try all four methods, compare
  .\adb-refresh-probe.ps1 -Action reset        # delete the settings keys again

Keep the target game/app in the foreground while you run it: `dumpsys display`
reports the mode the panel is actually running for whatever is on screen.
#>
[CmdletBinding()]
param(
    [ValidateSet('read', 'settings120', 'settings1', 'display', 'matchframe', 'sf', 'reset', 'probe')]
    [string]$Action = 'read',

    # Only used by -Action sf; 0 = auto-pick the highest-Hz mode.
    [int]$ModeId = 0,

    # SurfaceFlinger transaction code; 1035 is the old Android 12 value.
    [int]$SfCode = 1035,

    [string]$Serial = '',

    # Any adb on PATH works; pass a full path if it is not on PATH.
    [string]$Adb = 'adb'
)

$ErrorActionPreference = 'Stop'

if (-not (Get-Command $Adb -ErrorAction SilentlyContinue)) {
    throw "adb not found: $Adb (put platform-tools on PATH or pass -Adb <path>)"
}

function Get-Serial {
    if ($Serial) { return $Serial }
    $previous = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try { $out = & $Adb devices 2>&1 } finally { $ErrorActionPreference = $previous }
    $raw = (($out | ForEach-Object { "$_" }) -join "`n")
    $match = [regex]::Match($raw, '(?m)^(\S+)\s+device\s*$')
    if (-not $match.Success) {
        throw "No authorized device. adb says:`n$raw`nUnlock the phone and tap Allow on the USB-debugging dialog."
    }
    return $match.Groups[1].Value
}

$script:serial = Get-Serial
$script:model = $null
$script:android = $null

function Invoke-Shell([string]$command) {
    # adb writes warnings and Java exceptions to stderr. With
    # $ErrorActionPreference = 'Stop' those would abort the whole script, so
    # relax it here and fold stderr into the returned text.
    $previous = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        $result = & $Adb -s $script:serial shell $command 2>&1
        return ((($result | ForEach-Object { "$_" }) -join "`n").Trim())
    }
    finally {
        $ErrorActionPreference = $previous
    }
}

function Get-State {
    if (-not $script:model) {
        $script:model = Invoke-Shell 'getprop ro.product.model'
        $script:android = Invoke-Shell 'getprop ro.build.version.release'
    }

    # All three write keys live in `system`; the OPPO customization counter is in `secure`
    # (some third-party tools write it there).
    $raw = Invoke-Shell ("dumpsys display; echo __PEAK__; settings get system peak_refresh_rate;" +
        " echo __MIN__; settings get system min_refresh_rate;" +
        " echo __USER__; settings get system user_refresh_rate;" +
        " echo __OPLUS__; settings get secure oplus_customize_screen_refresh_rate;" +
        " echo __SVC__; service list | grep -i screenmode")

    $head = $raw
    $peak = ''
    $min = ''
    $user = ''
    $oplus = ''
    $svc = ''
    $sections = [regex]::Match(
        $raw,
        '(?s)^(.*?)__PEAK__\r?\n?(.*?)__MIN__\r?\n?(.*?)__USER__\r?\n?(.*?)__OPLUS__\r?\n?(.*?)__SVC__\r?\n?(.*)$')
    if ($sections.Success) {
        $head = $sections.Groups[1].Value
        $peak = $sections.Groups[2].Value.Trim()
        $min = $sections.Groups[3].Value.Trim()
        $user = $sections.Groups[4].Value.Trim()
        $oplus = $sections.Groups[5].Value.Trim()
        $svc = $sections.Groups[6].Value.Trim()
    }

    $modes = @()
    foreach ($m in [regex]::Matches($head, 'id=(\d+),[^}]*?width=(\d+), height=(\d+),[^}]*?(?:fps|refreshRate)=([0-9.]+)')) {
        $modes += [pscustomobject]@{
            Id     = [int]$m.Groups[1].Value
            Width  = [int]$m.Groups[2].Value
            Height = [int]$m.Groups[3].Value
            Hz     = [double]$m.Groups[4].Value
        }
    }
    $modes = @($modes | Sort-Object Id, Width, Height, Hz -Unique)

    $activeMatch = [regex]::Match($head, 'mActiveModeId=(\d+)')
    if (-not $activeMatch.Success) {
        $activeMatch = [regex]::Match($head, 'mActiveMode[^\n]*?id=(\d+)')
    }
    $activeId = if ($activeMatch.Success) { [int]$activeMatch.Groups[1].Value } else { -1 }

    $active = $modes | Where-Object { $_.Id -eq $activeId } | Select-Object -First 1
    $activeHz = if ($active) { $active.Hz } else { -1 }

    return [pscustomobject]@{
        Model    = $script:model
        Android  = $script:android
        Modes    = $modes
        ActiveId = $activeId
        ActiveHz = $activeHz
        Peak     = $peak
        Min      = $min
        User     = $user
        Oplus    = $oplus
        Vendor   = $svc
    }
}

function Show-State([string]$title) {
    $state = Get-State
    Write-Host ''
    Write-Host "=== $title ===" -ForegroundColor Cyan
    Write-Host ("device : {0} (Android {1})" -f $state.Model, $state.Android)

    if ($state.ActiveId -ge 0 -and $state.ActiveHz -gt 0) {
        Write-Host ("active : id={0}  {1} Hz" -f $state.ActiveId, $state.ActiveHz) -ForegroundColor Yellow
    }
    elseif ($state.ActiveId -ge 0) {
        Write-Host ("active : id={0}  (rate not found in mode list)" -f $state.ActiveId) -ForegroundColor DarkYellow
    }
    else {
        Write-Host 'active : not parsed (mActiveModeId missing)' -ForegroundColor DarkYellow
    }

    if ($state.Modes.Count -eq 0) {
        Write-Host 'modes  : none parsed - copy the dumpsys output to the assistant' -ForegroundColor DarkYellow
    }
    else {
        Write-Host 'modes  :'
        foreach ($mode in $state.Modes) {
            $mark = if ($mode.Id -eq $state.ActiveId) { '  <- active' } else { '' }
            Write-Host ("  id={0}  {1}x{2}  {3} Hz{4}" -f $mode.Id, $mode.Width, $mode.Height, $mode.Hz, $mark)
        }
    }

    Write-Host ("settings: peak={0}  min={1}  user={2}  oplus(secure)={3}" -f $state.Peak, $state.Min, $state.User, $state.Oplus)
    if ($state.Vendor) {
        Write-Host ("vendor  : " + ($state.Vendor -replace '\s+', ' ')) -ForegroundColor DarkGray
    }
    else {
        Write-Host 'vendor  : oplusscreenmode not found (App 的实验功能会显示「不可用」)' -ForegroundColor DarkGray
    }
    return $state
}

function Get-TargetMode($state) {
    $active = $state.Modes | Where-Object { $_.Id -eq $state.ActiveId } | Select-Object -First 1
    $candidates = $state.Modes
    if ($active) {
        $candidates = @($state.Modes | Where-Object {
            $_.Width -eq $active.Width -and $_.Height -eq $active.Height
        })
    }
    $best = $candidates | Sort-Object Hz -Descending | Select-Object -First 1
    if (-not $best) {
        throw 'No display mode parsed; the dumpsys format may have changed.'
    }
    return $best
}

function Format-Rate([double]$rate) {
    return $rate.ToString('0.#####', [System.Globalization.CultureInfo]::InvariantCulture)
}

function Invoke-Step([string]$label, [scriptblock]$action) {
    $before = Get-State
    $output = ''
    try {
        $output = ((& $action) -join ' ').Trim()
    }
    catch {
        $output = '[step error] ' + $_.Exception.Message
    }
    Start-Sleep -Milliseconds 1200
    $after = Get-State

    $verdict = if ($before.ActiveHz -lt 119 -and $after.ActiveHz -ge 119) {
        'WORKS'
    }
    elseif ($after.ActiveHz -ge 119) {
        'still high (inconclusive)'
    }
    else {
        'no effect'
    }

    $color = switch ($verdict) {
        'WORKS' { 'Green' }
        'no effect' { 'DarkYellow' }
        default { 'Gray' }
    }

    Write-Host ("{0,-30} -> {1,-22} ({2} Hz -> {3} Hz)" -f $label, $verdict, $before.ActiveHz, $after.ActiveHz) -ForegroundColor $color
    if ($output) {
        Write-Host ('   output: ' + ($output -replace '\s+', ' ')) -ForegroundColor DarkGray
    }

    return [pscustomobject]@{
        Label  = $label
        Before = $before.ActiveHz
        After  = $after.ActiveHz
        Result = $verdict
    }
}

switch ($Action) {
    'read' {
        Show-State 'current state' | Out-Null
    }

    'settings120' {
        Invoke-Shell 'settings put system peak_refresh_rate 120' | Out-Null
        Invoke-Shell 'settings put system min_refresh_rate 120' | Out-Null
        Start-Sleep -Milliseconds 1200
        Show-State 'after settings=120' | Out-Null
    }

    'settings1' {
        Invoke-Shell 'settings put system peak_refresh_rate 1' | Out-Null
        Invoke-Shell 'settings put system min_refresh_rate 1' | Out-Null
        Invoke-Shell 'settings put system user_refresh_rate 1' | Out-Null
        Start-Sleep -Milliseconds 1200
        Show-State 'after settings=1' | Out-Null
    }

    'display' {
        $state = Get-State
        $target = Get-TargetMode $state
        $rate = Format-Rate $target.Hz
        Write-Host ("set preferred mode: {0}x{1} {2} Hz" -f $target.Width, $target.Height, $rate)
        $command = "cmd display set-user-preferred-display-mode " + $target.Width + " " + $target.Height + " " + $rate
        $out = Invoke-Shell $command
        if ($out) { Write-Host ('output: ' + ($out -replace '\s+', ' ')) -ForegroundColor DarkGray }
        Start-Sleep -Milliseconds 1200
        Show-State 'after set-user-preferred-display-mode' | Out-Null
    }

    'matchframe' {
        $out = Invoke-Shell 'cmd display set-match-content-frame-rate-pref 0'
        if ($out) { Write-Host ('output: ' + ($out -replace '\s+', ' ')) -ForegroundColor DarkGray }
        Start-Sleep -Milliseconds 1200
        Show-State 'after match-content-frame-rate-pref=0' | Out-Null
    }

    'sf' {
        $state = Get-State
        $target = Get-TargetMode $state
        $id = if ($ModeId -gt 0) { $ModeId } else { $target.Id }
        Write-Host ("target mode id: {0}, transaction code: {1}" -f $id, $SfCode)
        $out = Invoke-Shell ("service call SurfaceFlinger " + $SfCode + " i32 " + $id)
        if ($out) { Write-Host ('output: ' + ($out -replace '\s+', ' ')) -ForegroundColor DarkGray }
        Start-Sleep -Milliseconds 1200
        Show-State ("after service call " + $SfCode + " " + $id) | Out-Null
    }

    'reset' {
        Invoke-Shell 'settings delete system peak_refresh_rate' | Out-Null
        Invoke-Shell 'settings delete system min_refresh_rate' | Out-Null
        Invoke-Shell 'settings delete system user_refresh_rate' | Out-Null
        Invoke-Shell 'settings delete secure oplus_customize_screen_refresh_rate' | Out-Null
        Start-Sleep -Milliseconds 800
        Show-State 'after reset' | Out-Null
    }

    'probe' {
        $baseline = Show-State 'baseline'
        $target = Get-TargetMode $baseline
        $targetRate = Format-Rate $target.Hz
        Write-Host ''
        Write-Host ("target mode: {0}x{1} {2} Hz (id={3})" -f $target.Width, $target.Height, $targetRate, $target.Id) -ForegroundColor Cyan

        $results = @()
        $results += Invoke-Step 'settings=120' {
            Invoke-Shell 'settings put system peak_refresh_rate 120'
            Invoke-Shell 'settings put system min_refresh_rate 120'
        }
        $results += Invoke-Step 'settings=1' {
            Invoke-Shell 'settings put system peak_refresh_rate 1'
            Invoke-Shell 'settings put system min_refresh_rate 1'
            Invoke-Shell 'settings put system user_refresh_rate 1'
        }
        $results += Invoke-Step ("preferred " + $targetRate + "Hz") {
            $command = "cmd display set-user-preferred-display-mode " + $target.Width + " " + $target.Height + " " + $targetRate
            Invoke-Shell $command
        }
        $results += Invoke-Step 'match-content=never' {
            Invoke-Shell 'cmd display set-match-content-frame-rate-pref 0'
        }
        $results += Invoke-Step ("service call " + $SfCode + " " + $target.Id) {
            Invoke-Shell ("service call SurfaceFlinger " + $SfCode + " i32 " + $target.Id)
        }

        Write-Host ''
        Write-Host '=== summary ===' -ForegroundColor Cyan
        foreach ($result in $results) {
            Write-Host ("  {0,-30} {1}" -f $result.Label, $result.Result)
        }

        if (@($results | Where-Object { $_.Result -eq 'WORKS' }).Count -gt 0) {
            Write-Host ''
            Write-Host 'At least one method worked. Switch to the target app and re-check the active mode;' -ForegroundColor Green
            Write-Host 'if it drops back to 60 there, that app itself is requesting 60 fps.' -ForegroundColor Green
        }
        elseif (@($results | Where-Object { $_.Result -like 'still high*' }).Count -eq $results.Count) {
            Write-Host ''
            Write-Host 'The panel was already at 120 Hz before every step, so nothing can be proven.' -ForegroundColor Yellow
            Write-Host 'Put the phone in 60 Hz mode (or open the 60 Hz app), then run -Action probe again.' -ForegroundColor Yellow
        }
        else {
            Write-Host ''
            Write-Host 'No method moved the panel to 120 Hz. Shell-level levers are not enough on this build;' -ForegroundColor Yellow
            Write-Host 'the remaining option is unlocking the bootloader and editing refresh_rate_config.xml with Magisk.' -ForegroundColor Yellow
        }
    }
}
