#requires -Version 7.4
param([Parameter(Mandatory)][int]$Transport, [Parameter(Mandatory)][string]$DeviceCode,
    [Parameter(Mandatory)][ValidateSet('appearance','saf-restore','media-session','owned-focus','business-ui','navigation-ui','quick-apps','home-output','home-split','home-rejected','home-unplug','home-renew','copy-output','home-copy')][string]$Mode,
    [ValidateSet('record','cold','updated','seed','verify')][string]$Phase,
    [string]$ScreenshotDirectory,
    [Parameter(Mandatory)][string]$Report,
    [string]$Adb = (Join-Path $env:LOCALAPPDATA 'Android/Sdk/platform-tools/adb.exe'),
    [ValidatePattern('^[a-f0-9]{32}$')][string]$QuickRun,
    [ValidateSet('shizuku_root','shizuku_shell','direct_root')][string]$RouteBackend,
    [ValidateRange(1,2147483647)][int]$Target)
$ErrorActionPreference = 'Stop'
if (Test-Path -LiteralPath $Report) { throw 'A fresh results path is required.' }
if ($Mode -eq 'saf-restore' -and $Phase -notin 'record','cold','updated') { throw 'Choose the SAF phase.' }
if ($Phase -and $Mode -ne 'saf-restore' -and !($Mode -eq 'quick-apps' -and $Phase -in 'seed','verify')) { throw 'Unexpected phase for this mode.' }
if (($Mode -eq 'quick-apps' -and [bool]$Phase) -ne [bool]$QuickRun) { throw 'Use the same QuickRun token for the seed and verify phases.' }
$routeTest = $Mode -in 'home-output','home-split','home-rejected','home-unplug','home-renew','copy-output','home-copy'
if ($Mode -eq 'home-renew' -and $RouteBackend -ne 'direct_root') { throw 'The renewal check requires the direct root backend.' }
if ($routeTest -ne [bool]$RouteBackend) { throw 'Choose the route backend for the output device test.' }
if (($Mode -in 'home-split','home-rejected','home-unplug','home-renew','copy-output','home-copy') -ne [bool]$Target) { throw 'Dual-output checks require the second device port ID.' }
if ($ScreenshotDirectory -and ($Mode -notin 'appearance','business-ui','media-session','navigation-ui','quick-apps','home-output','home-split','home-rejected','copy-output','home-copy' -or
        $Phase -eq 'verify' -or (Test-Path -LiteralPath $ScreenshotDirectory))) {
    throw 'Phone screenshots require a supported mode and a new directory.'
}
if ((& $Adb -t $Transport shell getprop ro.product.device).Trim() -ne $DeviceCode) { throw 'Unexpected device.' }
if ((& $Adb -t $Transport shell dumpsys activity services org.sonicroute.app) -match 'ServiceRecord\{.*SonicRouteConnectionService') {
    throw 'An active SonicRoute connection must finish first.'
}
$info = [Diagnostics.ProcessStartInfo]::new($Adb)
$info.UseShellExecute = $false
$info.CreateNoWindow = $true
$info.RedirectStandardOutput = $true
$arguments = @('-t',[string]$Transport,'shell','am','instrument','-w','-r')
if ($routeTest) {
    $scenario = if ($Mode -eq 'copy-output') { 'allow' } else { $Mode.Replace('-','_') }
    $arguments += @('-e','mode','route','-e','operation','local-copy','-e','scenario',$scenario,'-e','backend',$RouteBackend)
    if ($Target) { $arguments += @('-e','target',[string]$Target) }
}
else { $arguments += @('-e','mode',$Mode) }
if ($QuickRun) { $arguments += @('-e','quickPhase',$Phase,'-e','run',$QuickRun) }
elseif ($Phase) { $arguments += @('-e','phase',$Phase) }
if ($ScreenshotDirectory) {
    $evidence = [guid]::NewGuid().ToString('N')
    $null = New-Item -ItemType Directory -Path $ScreenshotDirectory
    $arguments += @('-e','evidence',$evidence)
}
$arguments += 'org.sonicroute.app.test/org.sonicroute.app.test.LanInteropRunner'
foreach ($argument in $arguments) { $info.ArgumentList.Add($argument) }
$child = [Diagnostics.Process]::Start($info)
$log = [Collections.Generic.List[string]]::new()
$images = [Collections.Generic.HashSet[string]]::new()
try {
    $readTimeout = [TimeSpan]::FromSeconds(55)
    while ($null -ne ($line = $child.StandardOutput.ReadLineAsync().WaitAsync($readTimeout).GetAwaiter().GetResult())) {
        $log.Add($line)
        if ($Mode -eq 'home-renew' -and $line -like 'INSTRUMENTATION_STATUS: exclusive=*') {
            $readTimeout = [TimeSpan]::FromSeconds(275)
        }
        if ($line -match '^INSTRUMENTATION_STATUS: disconnectTestOutput=(\d+)$') {
            Write-Output "Disconnect test output $($Matches[1]) now."
        }
        if ($line -eq 'INSTRUMENTATION_STATUS: launch=ready') {
            $null = & $Adb -t $Transport shell am start -W --windowingMode 1 -n org.sonicroute.app/.MainActivity
            if ($LASTEXITCODE -ne 0) { throw 'The product activity did not launch.' }
        }
        if ($ScreenshotDirectory -and $line -match '^INSTRUMENTATION_STATUS: image=((?:(?:(?:dark|light-en|landscape-en)-)?nav_(?:audio|devices|pc|rules|settings)|home-quick-(?:search|pinned|expanded|output|copy-start|copy-gain|copy-stopped)|route-(?:dialog|app-list|app-filtered|search-mt|search-package|search-empty|output-options|permission-entry|copy-start|copy-gain|copy-stopped)|rule-(?:editor|saved|paused)|owned-wav-(?:playing|paused))\.png)$') {
            $name = $Matches[1]
            if (!$images.Add($name)) { throw 'Duplicate screenshot.' }
            $image = Join-Path $ScreenshotDirectory $name
            & $Adb -t $Transport exec-out run-as org.sonicroute.app cat "cache/ui-$evidence/$name" > $image
            if ($LASTEXITCODE -ne 0 -or (Get-Item -LiteralPath $image).Length -lt 2048) { throw 'The phone screenshot is incomplete.' }
            $header = [IO.File]::ReadAllBytes($image)
            if ([Convert]::ToHexString($header,0,8) -ne '89504E470D0A1A0A') { throw 'Expected real PNG pixels from the phone.' }
            & $Adb -t $Transport shell run-as org.sonicroute.app rm "cache/ui-$evidence/$name"
        }
    }
    if (!$child.WaitForExit(5000) -or $child.ExitCode -ne 0 -or $log -notcontains 'INSTRUMENTATION_CODE: -1') {
        throw "Phone UI check failed ($Mode $Phase)."
    }
    if ($ScreenshotDirectory) {
        $expected=if ($Mode -eq 'navigation-ui') {5} elseif ($Mode -in 'quick-apps','copy-output','home-copy') {3} elseif ($routeTest) {1} elseif ($Mode -eq 'media-session') {2} elseif ($Mode -eq 'appearance') {
            if ($images.Contains('dark-nav_devices.png')) {15} else {9}
        } elseif ($images.Contains('route-permission-entry.png')) {10} else {9}
        if ($images.Count -ne $expected) { throw "Expected $expected phone screenshots, received $($images.Count)." }
        & $Adb -t $Transport shell run-as org.sonicroute.app rmdir "cache/ui-$evidence"
    }
} finally {
    $log | Set-Content -LiteralPath $Report -Encoding utf8
    if (!$child.HasExited) { $child.Kill() }
    $child.Dispose()
}
$log | Select-String 'INSTRUMENTATION_RESULT|INSTRUMENTATION_CODE'
