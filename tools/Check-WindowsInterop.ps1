#requires -Version 7.4
param(
    [Parameter(Mandatory)][string]$Checks,
    [Parameter(Mandatory)][string]$FullProduct,
    [string]$WindowsRepository,
    [Parameter(Mandatory)][string]$Results,
    [Parameter(Mandatory)][int]$Transport,
    [Parameter(Mandatory)][string]$DeviceCode,
    [ValidateSet('current','speaker','bluetooth')][string]$Output = 'current',
    [switch]$CheckVolume,
    [switch]$CheckServiceRestart,
    [switch]$CheckWifiReturn,
    [switch]$NearbyPairing,
    [ValidateRange(0,600)][int]$ConnectedWindowSeconds = 0,
    [switch]$PrivateUiHandoff,
    [string]$PrivateUiCapture,
    [switch]$UiMedia,
    [string]$ClipboardChecks,
    [string]$MediaChecks,
    [switch]$TemporaryMediaConsent,
    [string]$AliasChecks,
    [string]$FilesChecks,
    [switch]$ConfirmFixtureFile,
    [string]$ScreenChecks,
    [string]$CaptureChecks,
    [ValidateSet('bin.mt.plus','cn.wenyu.bodian')][string]$CapturePackage,
    [long]$CaptureMediaId,
    [string]$SoakChecks,
    [ValidateRange(10,43200)][int]$SoakSeconds = 180,
    [switch]$LockDuringSoak,
    [switch]$BackgroundDuringSoak,
    [string]$Adb = (Join-Path $env:LOCALAPPDATA 'Android/Sdk/platform-tools/adb.exe')
)
$ErrorActionPreference = 'Stop'
$root = [IO.Path]::GetFullPath($Results)
if (Test-Path -LiteralPath $root) { throw 'Choose a fresh result directory.' }
if ((& $Adb -t $Transport shell getprop ro.product.device).Trim() -ne $DeviceCode) { throw 'Unexpected test device.' }
if ((& $Adb -t $Transport shell dumpsys activity services org.sonicroute.app) -match 'ServiceRecord\{' -notmatch 'org\.sonicroute\.platform\.MediaAccessService') {
    throw 'The phone already has an active SonicRoute service.'
}
$run = [guid]::NewGuid().ToString('N')
if ($CheckWifiReturn -and ($CheckServiceRestart -or $CheckVolume -or $ClipboardChecks -or $FilesChecks -or $AliasChecks -or $ScreenChecks -or $CaptureChecks -or $MediaChecks -or $SoakChecks)) {
    throw 'The physical Wi-Fi return test owns one dedicated run.'
}
if ($PrivateUiCapture) {
    $PrivateUiCapture=(Get-Item -LiteralPath $PrivateUiCapture -ErrorAction Stop).FullName
    $PrivateUiHandoff=$true
    if (!$ConnectedWindowSeconds) { $ConnectedWindowSeconds=180 }
}
if ($UiMedia -and !$PrivateUiCapture) {throw 'Owned media screenshots require the private UI capture script.'}
if ($PrivateUiHandoff -and (!$ConnectedWindowSeconds -or $CheckWifiReturn -or $CheckServiceRestart)) {
    throw 'The private-window run needs a bounded capture interval.'
}
if ($TemporaryMediaConsent -and !$MediaChecks -and !$UiMedia) {throw 'Temporary media sharing requires the owned WAV fixture.'}
if ($CapturePackage) {
    if (!$CaptureChecks -or $CaptureMediaId -le 0) { throw 'A capture checker and test recording are required.' }
    $captureUri = "content://media/external/audio/media/$CaptureMediaId"
    $source = & $Adb -t $Transport shell content query --uri $captureUri --projection _display_name
    if ($source -notmatch '_display_name=SonicRoute-Interop-[A-F0-9]+\.wav$') { throw 'The capture source must be a generated test recording.' }
    $component = if ($CapturePackage -eq 'bin.mt.plus') { 'bin.mt.plus/.MusicPlayerActivity' } else { 'cn.wenyu.bodian/.EntryActivity' }
}
$profile = Join-Path $root "SonicRoute.NativeCandidate/$run/Full/data"
$null = New-Item -ItemType Directory -Path $profile
$candidateCopy = Join-Path $root 'product/SonicRoute.exe'
$null = New-Item -ItemType Directory -Path (Split-Path $candidateCopy)
Copy-Item -LiteralPath ([IO.Path]::GetFullPath($FullProduct)) -Destination $candidateCopy
$FullProduct = $candidateCopy
$windowsRoots = if ($WindowsRepository) { $WindowsRepository } else {
    foreach ($relative in '../../SonicRoute','../..','../../当前项目') { Join-Path $PSScriptRoot $relative }
}
$baselineConfig = $windowsRoots | ForEach-Object { Join-Path $_ 'Native/Measurements/IdleProfile.json' } |
    Where-Object { Test-Path -LiteralPath $_ -PathType Leaf } | Select-Object -First 1
if (!$baselineConfig) { throw 'Supply -WindowsRepository with the SonicRoute Windows source checkout.' }
Copy-Item -LiteralPath $baselineConfig -Destination (Join-Path $profile 'config.json')
if ($PrivateUiCapture) {
    $config=Get-Content -Raw -LiteralPath (Join-Path $profile 'config.json') | ConvertFrom-Json -AsHashtable
    $config.MainSidebarCollapsed=$false
    $config.QuickPanelShowPhoneAudio=$true
    $config | ConvertTo-Json -Depth 14 | Set-Content (Join-Path $profile 'config.json') -Encoding utf8
}
function Start-Child([string]$Command, [string[]]$Arguments, [switch]$IsCandidate) {
    $info = [Diagnostics.ProcessStartInfo]::new($Command)
    $info.UseShellExecute = $false
    $info.CreateNoWindow = $true
    $info.RedirectStandardInput = $true
    $info.RedirectStandardOutput = $true
    $info.RedirectStandardError = $true
    foreach ($arg in $Arguments) { $info.ArgumentList.Add($arg) }
    if ($IsCandidate) {
        $info.Environment['SONICROUTE_CANDIDATE_ROOT'] = $root
        $info.Environment['SONICROUTE_CANDIDATE_ID'] = $run
        $info.Environment['SONICROUTE_DISABLE_DEFAULT_HOTKEYS'] = '1'
    }
    return [Diagnostics.Process]::Start($info)
}
function Read-Line([Diagnostics.Process]$Child, [int]$Seconds) {
    return $Child.StandardOutput.ReadLineAsync().WaitAsync([TimeSpan]::FromSeconds($Seconds)).GetAwaiter().GetResult()
}
$phoneCursor = @{ Next = 0 }
function Read-PhoneLine([int]$Seconds) {
    if (!$CheckWifiReturn) { return Read-Line $instrument $Seconds }
    $until = [DateTime]::UtcNow.AddSeconds($Seconds)
    do {
        $lines = @(& $Adb -t $Transport exec-out run-as org.sonicroute.app cat "cache/interop-$run.events" 2>$null | Where-Object { $_ -match '^INSTRUMENTATION_STATUS: ' })
        if ($lines.Count -gt $phoneCursor.Next) { $item = $lines[$phoneCursor.Next]; $phoneCursor.Next++; return $item }
        Start-Sleep -Milliseconds 180
    } while ([DateTime]::UtcNow -lt $until)
    throw 'The detached phone fixture did not reach its next pre-roam checkpoint.'
}
function Control([string]$Verb) {
    $tool = Start-Child $FullProduct @('--control', $Verb) -IsCandidate
    try {
        $read = $tool.StandardOutput.ReadToEndAsync()
        if (!$tool.WaitForExit(8000) -or $tool.ExitCode -ne 0) { throw "Isolated control failed ($Verb)." }
        return $read.Result
    } finally { $tool.Dispose() }
}
function Record([string]$Value) {
    if ($Value -match '(?i)sonicroute://|(?:^|[?&])s=|INSTRUMENTATION_STATUS: wrapped=') { throw 'Unexpected sensitive result.' }
    $Value | Add-Content -LiteralPath (Join-Path $root 'interop.log') -Encoding utf8
    Write-Output $Value
}
function Measure-LockState([switch]$WithUidEstimate) {
    & (Join-Path $PSScriptRoot 'Get-AndroidPowerSample.ps1') -Adb $Adb -Transport $Transport -WithUidEstimate:$WithUidEstimate
}
function Publish-UiReceipt([string]$Name,$Content) {
    $temporary=Join-Path $root ($Name+'.pending')
    [IO.File]::WriteAllText($temporary,($Content | ConvertTo-Json -Depth 6))
    [IO.File]::Move($temporary,(Join-Path $root $Name))
}
if ($LockDuringSoak -and !$SoakChecks) { throw 'A live soak check is required for the screen-off measurement.' }
if ($BackgroundDuringSoak -and !$SoakChecks) {throw 'Background evidence requires a live soak check.'}
$rsa = [Security.Cryptography.RSA]::Create(3072)
$hostTest = $instrument = $server = $uiWorker = $null
try {
    Record "FULL_SHA256 $((Get-FileHash -LiteralPath $FullProduct).Hash)"
    $entry = if ($NearbyPairing) { '--srap-live-nearby' } else { '--srap-live-pcm' }
    $hostTest = Start-Child (Get-Command dotnet).Source @([IO.Path]::GetFullPath($Checks),$entry,$profile,$Output)
    $errors = $hostTest.StandardError.ReadToEndAsync()
    $pin = $null
    do {
        $line = Read-Line $hostTest 20
        if ($null -eq $line) { throw 'Windows probe exited before invitation.' }
        if ($line -match '^PUBLIC_PIN ([0-9A-F]{64})$') { $pin = $Matches[1] }
    } until ($line -eq $(if ($NearbyPairing) { 'NEARBY' } else { 'INVITE' }))
    if (!$pin) { throw 'Windows public pin unavailable.' }
    $wrap = [Convert]::ToBase64String($rsa.ExportSubjectPublicKeyInfo()).TrimEnd('=').Replace('+','-').Replace('/','_')
    $aliasFlag = if ($AliasChecks) { 'yes' } else { 'no' }
    $clipboardFlag = if ($ClipboardChecks) { 'yes' } else { 'no' }
    $confirmFileFlag = if ($FilesChecks -and $ConfirmFixtureFile) { 'yes' } else { 'no' }
    $suiteSeconds = 360 + $ConnectedWindowSeconds + $(if ($SoakChecks) { $SoakSeconds } else { 0 })
    $captureFlag = if ($CapturePackage) { $CapturePackage } else { 'none' }
    $restartFlag = if ($CheckServiceRestart) { 'yes' } else { 'no' }
    $mediaFlag = if ($MediaChecks) { 'yes' } else { 'no' }
    $consentFlag = if ($TemporaryMediaConsent) { 'yes' } else { 'no' }
    $phoneArgs = @('-t', [string]$Transport,'shell','am','instrument')
    $wifiFlag = if ($CheckWifiReturn) { 'yes' } else { $phoneArgs += @('-w','-r'); 'no' }
    $phoneArgs += @('-e','wifiReturn',$wifiFlag,'-e','alias',$aliasFlag,'-e','clipboard',$clipboardFlag,'-e','confirmFixtureFile',$confirmFileFlag,'-e','captureSource',$captureFlag,'-e','restart',$restartFlag,'-e','media',$mediaFlag,'-e','temporaryMediaConsent',$consentFlag,'-e','seconds',[string]$suiteSeconds,'-e','pin',$pin,
        '-e','run',$run,'-e','wrap',$wrap,'org.sonicroute.app.test/org.sonicroute.app.test.LanInteropRunner')
    if ($PrivateUiCapture) {
        $phoneArgs=$phoneArgs[0..($phoneArgs.Count-2)]+@('-e','liveUi','yes','-e','uiMedia',$(if($UiMedia){'yes'}else{'no'}),$phoneArgs[-1])
    }
    if ($BackgroundDuringSoak) {
        $phoneArgs=$phoneArgs[0..($phoneArgs.Count-2)]+@('-e','backgroundSoak','yes',$phoneArgs[-1])
    }
    if ($NearbyPairing) {
        $phoneArgs=$phoneArgs[0..($phoneArgs.Count-2)]+@('-e','nearby','yes',$phoneArgs[-1])
    }
    $instrument = Start-Child $Adb $phoneArgs
    $instrumentErrors = $instrument.StandardError.ReadToEndAsync()
    do {
        $line = Read-PhoneLine 60
        if ($null -eq $line -or $line -match 'interop=failed|INSTRUMENTATION_FAILED') { throw "Android test did not issue an invitation: $line" }
        if ($line -eq 'INSTRUMENTATION_STATUS: launch=ready') {
            $null = & $Adb -t $Transport shell am start -W --windowingMode 1 -n org.sonicroute.app/.MainActivity
            if ($LASTEXITCODE -ne 0) { throw 'Android product activity failed to launch.' }
        }
    } until (($NearbyPairing -and $line -match '^INSTRUMENTATION_STATUS: nearby_service=(sr-[a-f0-9]{8}(?:-[0-9]+)?)$') -or
             (!$NearbyPairing -and $line -match '^INSTRUMENTATION_STATUS: wrapped=([a-zA-Z0-9+/=]+)$'))
    if ($NearbyPairing) {
        $hostTest.StandardInput.WriteLine($Matches[1])
        $hostTest.StandardInput.Flush()
        do {
            $line=Read-Line $hostTest 35
            if ($null -eq $line) {throw ('Nearby discovery or pairing failed. '+$errors.Result)}
            if ($line -notmatch '^COMPARE ') {Record $line}
        } until ($line -match '^COMPARE ([a-f0-9]{64})$')
        $windowsCode=$Matches[1]
        do {
            $line=Read-PhoneLine 25
            if ($null -eq $line -or $line -match 'interop=failed|INSTRUMENTATION_CODE:') {throw 'Phone comparison did not become visible.'}
        } until ($line -match '^INSTRUMENTATION_STATUS: nearby_compare=([a-f0-9]{64})$')
        if ($Matches[1] -cne $windowsCode) {throw 'The two independently calculated comparison codes differ.'}
        & $Adb -t $Transport shell "run-as org.sonicroute.app sh -c 'echo $windowsCode > cache/interop-$run.nearby'"
        if ($LASTEXITCODE) {throw 'Unable to deliver the comparison for this test session.'}
        $hostTest.StandardInput.WriteLine('APPROVE')
        $hostTest.StandardInput.Flush()
        Record 'PASS nearby pairing compared both local codes, approved both participants and used no clipboard.'
    } else {
        $plaintext = $rsa.Decrypt([Convert]::FromBase64String($Matches[1]), [Security.Cryptography.RSAEncryptionPadding]::OaepSHA256)
        try { $hostTest.StandardInput.WriteLine([Text.Encoding]::UTF8.GetString($plaintext)); $hostTest.StandardInput.Flush() }
        finally { [Array]::Clear($plaintext) }
    }
    while ($null -ne ($line = Read-Line $hostTest 80)) { Record $line }
    if (!$hostTest.WaitForExit(6000) -or $hostTest.ExitCode -ne 0) { Record $errors.Result; throw 'Windows PCM interoperability failed.' }
    do {
        $line = Read-PhoneLine 25
        if ($null -eq $line) { throw 'Android session ended before clean disconnect.' }
    } until ($line -eq 'INSTRUMENTATION_STATUS: peer=disconnected')
    $watch = [Diagnostics.Stopwatch]::StartNew()
    $server = Start-Child $FullProduct @() -IsCandidate
    do {
        $line = Read-PhoneLine 50
        if ($null -eq $line) { throw 'Native Full did not reconnect.' }
    } until ($line -eq 'INSTRUMENTATION_STATUS: peer=connected')
    $elapsed = $watch.ElapsedMilliseconds
    $status = (Control 'status') | ConvertFrom-Json
    if ($status.Pid -ne $server.Id -or !$status.NativeAot -or $status.Edition -ne 'Full' -or
        [IO.Path]::GetFullPath($status.DataDirectory) -ne [IO.Path]::GetFullPath($profile)) { throw 'Unexpected product instance.' }
    Record "Native Full PID=$($server.Id) restored the paired mTLS connection in ${elapsed}ms."
    if ($ConnectedWindowSeconds) {
        if ($PrivateUiHandoff) {
            $null = Control 'exit'
            if (!$server.WaitForExit(10000) -or $server.ExitCode -ne 0) {throw 'The isolated desktop candidate did not release its profile.'}
            do {
                $notice = Read-PhoneLine 20
                if ($null -eq $notice) {throw 'Android did not observe the first desktop session close.'}
            } until ($notice -eq 'INSTRUMENTATION_STATUS: peer=disconnected')
            Record 'PRIVATE_UI_READY Original Full exited cleanly; its isolated profile can be opened on the private desktop.'
        }
        $readyInfo = [ordered]@{Pid=$server.Id; CandidateId=$run; CandidateRoot=$root; Executable=$FullProduct; FullSha256=(Get-FileHash -LiteralPath $FullProduct).Hash; TrustedData=$profile; PhoneTransport=$Transport; PrivateDesktop=[bool]$PrivateUiHandoff}
        $readyInfo | ConvertTo-Json | Set-Content -LiteralPath (Join-Path $root 'ui-window.json')
        if ($PrivateUiCapture) {
            $arguments=@('-NoProfile','-NonInteractive','-File',$PrivateUiCapture,'-Handoff',(Join-Path $root 'ui-window.json'),'-Seconds',[string]$ConnectedWindowSeconds)
            if ($UiMedia) { $arguments+='-Media' }
            $uiWorker=Start-Child (Get-Command pwsh).Source $arguments
            $uiOutput=$uiWorker.StandardOutput.ReadToEndAsync()
            $uiErrors=$uiWorker.StandardError.ReadToEndAsync()
        }
        if (!$PrivateUiHandoff) {Record 'CONNECTED_UI_READY Android and Native Full share a real trusted session.'}
        $finishAt = [DateTime]::UtcNow.AddSeconds($ConnectedWindowSeconds)
        if ($PrivateUiHandoff) {
            do {
                $remaining = [int][Math]::Ceiling(($finishAt-[DateTime]::UtcNow).TotalSeconds)
                if ($remaining -le 0) {throw 'No authenticated private desktop session.'}
                if ($uiWorker) {
                    $read=$instrument.StandardOutput.ReadLineAsync()
                    $which=[Threading.Tasks.Task]::WhenAny([Threading.Tasks.Task[]]@($read,$uiWorker.WaitForExitAsync())).WaitAsync([TimeSpan]::FromSeconds($remaining)).GetAwaiter().GetResult()
                    if (![object]::ReferenceEquals($which,$read)) {throw ('Private desktop exited before the phone reconnected. '+$uiErrors.Result)}
                    $notice=$read.GetAwaiter().GetResult()
                } else { $notice = Read-PhoneLine $remaining }
                if ($null -eq $notice) {throw 'Android ended before the private desktop connected.'}
            } until ($notice -eq 'INSTRUMENTATION_STATUS: peer=connected')
            [DateTime]::UtcNow.ToString('o') | Set-Content -LiteralPath (Join-Path $root 'ui-peer-live.txt')
            Record 'PASS Android independently observed the same trusted PC reconnect on the private desktop.'
        }
        $phoneShot=$false
        $mediaChecked=$false
        while (!(Test-Path -LiteralPath (Join-Path $root 'ui-window.done')) -and [DateTime]::UtcNow -lt $finishAt) {
            if (!$PrivateUiHandoff -and $server.HasExited) { throw 'The authenticated product instance left before UI inspection.' }
            if ($uiWorker -and $uiWorker.HasExited -and $uiWorker.ExitCode -ne 0) { throw ('Private window verification failed. '+$uiErrors.Result) }
            if ($uiWorker -and !$phoneShot -and (Test-Path -LiteralPath (Join-Path $root 'ui-phone.requested'))) {
                $phoneShot=$true
                $imageDir=Join-Path $root 'ui/android'
                $null=New-Item -ItemType Directory -Path $imageDir -Force
                $expected=@('connected-peer.png')
                if ($UiMedia) { $expected+='connected-owned-wav.png' }
                $seen=@{}
                $mediaReady=$false
                & $Adb -t $Transport shell run-as org.sonicroute.app touch "cache/interop-$run.ui"
                if ($LASTEXITCODE -ne 0) {throw 'Phone was unavailable for the paired window request.'}
                do {
                    $remaining=[int][Math]::Ceiling(($finishAt-[DateTime]::UtcNow).TotalSeconds)
                    if ($remaining -le 0) {throw 'Phone frames exceeded the private window deadline.'}
                    $notice=Read-PhoneLine ([Math]::Min(45,$remaining))
                    if ($null -eq $notice -or $notice -match 'interop=failed|peer=disconnected') {throw 'Phone identity or visible surface was lost during capture.'}
                    if ($notice -match '^INSTRUMENTATION_STATUS: windows_media_ready=(yes|no)$') {$mediaReady=$Matches[1] -eq 'yes'}
                    if ($notice -match '^INSTRUMENTATION_STATUS: image=(connected-(?:peer|owned-wav)\.png)$') {
                        $name=$Matches[1]
                        if ($name -notin $expected -or $seen.ContainsKey($name)) {throw 'Unexpected repeated phone frame.'}
                        $destination=Join-Path $imageDir $name
                        & $Adb -t $Transport exec-out run-as org.sonicroute.app cat "cache/ui-$run/$name" > $destination
                        if ($LASTEXITCODE -ne 0) {throw 'The requested phone frame could not be read.'}
                        $bytes=[IO.File]::ReadAllBytes($destination)
                        if ($bytes.Length -lt 2048 -or [Convert]::ToHexString($bytes,0,8) -ne '89504E470D0A1A0A') {throw 'Incomplete phone window pixels.'}
                        $seen[$name]=@{sha256=(Get-FileHash -LiteralPath $destination).Hash;receivedUtc=[DateTimeOffset]::UtcNow.ToString('o')}
                    }
                } until ($notice -match '^INSTRUMENTATION_STATUS: phone_ui=(peer|peer_and_owned_wav)$')
                if (!$seen.ContainsKey('connected-peer.png')) {throw 'Missing verified phone connection window.'}
                if (($Matches[1] -eq 'peer_and_owned_wav') -ne $seen.ContainsKey('connected-owned-wav.png')) {throw 'Phone media frame and its confirmation differed.'}
                Publish-UiReceipt 'ui-phone.done' @{role='verified paired peer';source='foreground Android Activity PixelCopy';soleOwnedPlaying=$mediaReady;files=$seen}
            }
            if ($uiWorker -and !$mediaChecked -and (Test-Path -LiteralPath (Join-Path $root 'ui-media.requested'))) {
                $mediaChecked=$true
                & $Adb -t $Transport shell run-as org.sonicroute.app touch "cache/interop-$run.ui-verify"
                if ($LASTEXITCODE -ne 0) {throw 'Phone unavailable for media identity readback.'}
                do {
                    $remaining=[int][Math]::Ceiling(($finishAt-[DateTime]::UtcNow).TotalSeconds)
                    if ($remaining -le 0) {throw 'Media identity readback deadline expired.'}
                    $notice=Read-PhoneLine ([Math]::Min(18,$remaining))
                    if ($null -eq $notice -or $notice -match 'interop=failed|peer=disconnected') {throw 'Phone disconnected before media identity readback.'}
                } until ($notice -match '^INSTRUMENTATION_STATUS: windows_media_verified=(yes|no)$')
                Publish-UiReceipt 'ui-media-confirmed.json' @{soleOwnedPlaying=($Matches[1] -eq 'yes');checkedUtc=[DateTimeOffset]::UtcNow.ToString('o')}
            }
            Start-Sleep -Milliseconds 400
        }
        if ($PrivateUiHandoff -and !(Test-Path -LiteralPath (Join-Path $root 'ui-window.done'))) { throw 'Private desktop capture did not finish in time.' }
        if ($uiWorker -and (!$phoneShot -or !$uiWorker.WaitForExit(12000) -or $uiWorker.ExitCode -ne 0)) {throw 'Both ends did not complete the requested paired screenshot.'}
    }
    if ($CheckWifiReturn) {
        $phoneFile = Join-Path $profile 'android-phone.json'
        $initial = @((Get-Content -LiteralPath $phoneFile -Raw | ConvertFrom-Json).Phones | Where-Object AppPublicKeySha256)[0]
        $oldEnd = [Net.IPEndPoint]::Parse($initial.LastAppAddress)
        function Product-OwnsEndpoint([Net.IPEndPoint]$Endpoint) {
            $filter = 'OwningProcess = {0} AND State = 5' -f $server.Id
            return [bool]@(Get-CimInstance -Namespace root/StandardCimv2 -ClassName MSFT_NetTCPConnection -Filter $filter -ErrorAction Stop |
                Where-Object { $_.RemotePort -eq $Endpoint.Port -and ([Net.IPAddress]::Parse($_.RemoteAddress)).MapToIPv6().Equals($Endpoint.Address.MapToIPv6()) }).Count
        }
        if (!(Product-OwnsEndpoint $oldEnd)) { throw 'The original Full process does not own the authenticated socket.' }
        & $Adb -t $Transport shell run-as org.sonicroute.app touch "cache/interop-$run.roam"
        do { $line=Read-PhoneLine 12 } until ($line -eq 'INSTRUMENTATION_STATUS: roam=armed')
        Record 'WIFI_RETURN_READY Same Native Full PID and paired phone authenticated. The phone may now leave and return to Wi-Fi.'
        $lost = $false; $restored = $false; $until = [Datetime]::UtcNow.AddSeconds(180)
        while (!$restored -and [DateTime]::UtcNow -lt $until) {
            if ($server.HasExited) { throw 'The observed Full instance exited.' }
            if (!$lost -and !(Product-OwnsEndpoint $oldEnd)) { $lost = $true; $watch.Restart(); Record 'WIFI_RETURN observed original product socket close' }
            if ($lost) {
                $saved = @((Get-Content -LiteralPath $phoneFile -Raw | ConvertFrom-Json).Phones | Where-Object { $_.Id -eq $initial.Id -and $_.AppPublicKeySha256 -eq $initial.AppPublicKeySha256 })
                if ($saved.Count -ne 1) { throw 'The trusted profile changed during the return test.' }
                $last = [Net.IPEndPoint]::Parse($saved[0].LastAppAddress)
                if (!$last.Equals($oldEnd) -and (Product-OwnsEndpoint $last)) {
                    $restored=$true; Record "PASS same Native Full PID and trusted profile authenticated a new endpoint after Wi-Fi returned ($($watch.ElapsedMilliseconds)ms after observed socket loss); no ADB command during recovery."
                }
            }
            if (!$restored) { Start-Sleep -Milliseconds 400 }
        }
        if (!$restored) { throw 'No confirmed new authenticated endpoint was observed after Wi-Fi departure.' }
        Start-Sleep -Seconds 3
        $null = Control 'exit'
        if (!$server.WaitForExit(10000) -or $server.ExitCode -ne 0) { throw 'Isolated product exit failed.' }
        Record 'The detached phone fixture retires its single test peer after observing its authenticated return.'
        return
    }
    if ($CheckServiceRestart) {
        & $Adb -t $Transport shell run-as org.sonicroute.app touch "cache/interop-$run.restart"
        if ($LASTEXITCODE -ne 0) { throw 'Unable to start the scoped listener restart.' }
        $portChange = $null
        do {
            $line = Read-Line $instrument 100
            if ($null -eq $line -or $line -match 'interop=failed') { throw 'The restarted phone listener did not reconnect.' }
            if ($line -eq 'INSTRUMENTATION_STATUS: restart=stopped') { Record 'PHONE_RESTART stopped'; $watch.Restart() }
            if ($line -match '^INSTRUMENTATION_STATUS: restart=(new_port|same_port)$') { $portChange = $Matches[1]; Record "PHONE_RESTART listening $portChange" }
        } until ($line -eq 'INSTRUMENTATION_STATUS: restart=reconnected')
        if (!$portChange -or $server.HasExited -or ((Control 'status') | ConvertFrom-Json).Pid -ne $server.Id) { throw 'The original isolated Full instance was lost.' }
        Record "PASS the same Native Full instance recovered the pinned phone after its listener reopened ($portChange, $($watch.ElapsedMilliseconds)ms from stopped)."
    }
    if (!$server.HasExited) {$null = Control 'exit'}
    if (!$server.WaitForExit(10000) -or $server.ExitCode -ne 0) { throw 'Native Full did not exit cleanly.' }
    $extra = @()
    $runClipboard = [bool]$ClipboardChecks
    if ($runClipboard) {
        & $Adb -t $Transport shell run-as org.sonicroute.app touch "cache/interop-$run.clip-opt"
        if ($LASTEXITCODE -ne 0) { throw 'Unable to prepare the local clipboard test.' }
        do {
            $line = Read-Line $instrument 18
            if ($null -eq $line) { throw 'The phone did not check the local clipboard.' }
        } until ($line -match '^INSTRUMENTATION_STATUS: clipboard=(prepared|skipped_nonempty)$')
        $runClipboard = $Matches[1] -eq 'prepared'
    }
    if ($CheckVolume) { $extra += ,@($Checks, '--srap-live-volume') }
    if ($runClipboard) { $extra += ,@($ClipboardChecks, '--srap-live-clipboard') }
    if ($MediaChecks) {
        $selection=if ($TemporaryMediaConsent) {'fixture-control'} else {'fixture'}
        $extra += ,@($MediaChecks, '--srap-live-media',$selection)
    }
    if ($ScreenChecks) { $extra += ,@($ScreenChecks, '--srap-live-screen') }
    if ($CaptureChecks) {
        $captureArgs=@($CaptureChecks, '--srap-live-capture')
        if ($CapturePackage) { $captureArgs+=$CapturePackage }
        $extra += ,$captureArgs
    }
    if ($FilesChecks) { $extra += ,@($FilesChecks, '--srap-live-files') }
    if ($AliasChecks) { $extra += ,@($AliasChecks, '--srap-live-alias',[string]$Transport,'keep-adb') }
    if ($SoakChecks) { $extra += ,@($SoakChecks, '--srap-live-soak',[string]$SoakSeconds) }
    foreach ($probe in $extra) {
        $arguments = @([IO.Path]::GetFullPath($probe[0]), $probe[1], $profile)
        if ($probe.Count -gt 2) { $arguments += $probe[2..($probe.Count-1)] }
        $extraProcess = Start-Child (Get-Command dotnet).Source $arguments
        try {
            $extraErrors = $extraProcess.StandardError.ReadToEndAsync()
            $readTimeout=if ($probe[1] -eq '--srap-live-soak') { [Math]::Min(665,[Math]::Max(185,$SoakSeconds+60)) } else {185}
            while ($null -ne ($line = Read-Line $extraProcess $readTimeout)) {
                Record $line
                if ($TemporaryMediaConsent -and $probe[1] -eq '--srap-live-media' -and $line -eq 'MEDIA_FIXTURE_KEY_REQUIRED') {
                    & $Adb -t $Transport shell run-as org.sonicroute.app touch "cache/interop-$run.media-lookup"
                    $until=[DateTime]::UtcNow.AddSeconds(12)
                    do {
                        $mediaKey=((& $Adb -t $Transport exec-out run-as org.sonicroute.app cat "cache/interop-$run.media-key" 2>$null) -join '').Trim()
                        if ($mediaKey -match '^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$') {break}
                        Start-Sleep -Milliseconds 150
                    } while ([DateTime]::UtcNow -lt $until)
                    if ($mediaKey -notmatch '^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$') {throw 'The phone did not confirm the private test WAV identity.'}
                    $extraProcess.StandardInput.WriteLine($mediaKey)
                    $extraProcess.StandardInput.Flush()
                }
                if ($probe[1] -eq '--srap-live-soak' -and $line -match '^SOAK_SAMPLE number=1 ') {
                    & $Adb -t $Transport shell run-as org.sonicroute.app touch "cache/interop-$run.soak-idle"
                    if ($LASTEXITCODE -ne 0) { throw 'Unable to suspend test instrumentation sampling.' }
                    if ($LockDuringSoak) {
                        & $Adb -t $Transport shell input keyevent KEYCODE_SLEEP
                        Start-Sleep -Milliseconds 600
                        $lockStart = Measure-LockState -WithUidEstimate
                        $lockStart | ConvertTo-Json | Set-Content -LiteralPath (Join-Path $root 'screen-off-start.json')
                        Record "LOCK_START wakefulness=$($lockStart.Wakefulness)"
                    }
                }
                if ($LockDuringSoak -and $probe[1] -eq '--srap-live-soak' -and $line -match '^SOAK_SAMPLE number=(\d+) ' -and [int]$Matches[1] -gt 1) {
                    Measure-LockState | ConvertTo-Json -Compress | Add-Content -LiteralPath (Join-Path $root 'screen-off-samples.jsonl')
                }
                if ($LockDuringSoak -and $probe[1] -eq '--srap-live-soak' -and $line -match '^SOAK_RESULT ') {
                    $lockEnd = Measure-LockState -WithUidEstimate
                    $lockEnd | ConvertTo-Json | Set-Content -LiteralPath (Join-Path $root 'screen-off-end.json')
                    Record "LOCK_END wakefulness=$($lockEnd.Wakefulness)"
                }
                if ($CapturePackage -and $probe[1] -eq '--srap-live-capture') {
                    if ($line -eq 'CAPTURE_GRANT_REQUIRED') {
                        $null = & $Adb -t $Transport shell am start -W --activity-single-top --windowingMode 1 -n org.sonicroute.app/.MainActivity
                        if ($LASTEXITCODE -ne 0) { throw 'The product did not regain foreground for the capture consent.' }
                        & $Adb -t $Transport shell run-as org.sonicroute.app touch "cache/interop-$run.capture"
                        if ($LASTEXITCODE -ne 0) { throw 'The capture fixture could not open its scoped consent dialog.' }
                        do {
                            $phoneNotice=Read-PhoneLine 18
                            if ($null -eq $phoneNotice -or $phoneNotice -match 'interop=failed|INSTRUMENTATION_CODE:') {throw "System audio chooser was not observed. $phoneNotice"}
                            if ($phoneNotice -match '^INSTRUMENTATION_STATUS: capture_failure=[a-zA-Z0-9_-]+$') {Record $phoneNotice}
                            if ($phoneNotice -eq 'INSTRUMENTATION_STATUS: capture=audio_runtime_permission_required') {Record 'PHONE_AUDIO_PERMISSION_FOCUSED User action required on the phone.'}
                            if ($phoneNotice -eq 'INSTRUMENTATION_STATUS: capture=system_consent_focused') {Record "PHONE_AUDIO_SYSTEM_CHOOSER_FOCUSED User action required on the phone for the dedicated $CapturePackage test audio."}
                            if ($phoneNotice -eq 'INSTRUMENTATION_STATUS: capture=system_chooser_png') {
                                $png=Join-Path $root 'phone-audio-system-chooser.png'
                                & $Adb -t $Transport exec-out run-as org.sonicroute.app cat "cache/interop-$run.chooser.png" > $png
                                $bytes=[IO.File]::ReadAllBytes($png)
                                if ($LASTEXITCODE -or $bytes.Length -lt 2048 -or [Convert]::ToHexString($bytes,0,8) -ne '89504E470D0A1A0A') {throw 'Incomplete phone system chooser picture.'}
                                & $Adb -t $Transport shell run-as org.sonicroute.app rm "cache/interop-$run.chooser.png"
                            }
                        } until ($phoneNotice -eq 'INSTRUMENTATION_STATUS: capture=system_consent_required')
                        $consentBy=[datetime]::UtcNow.AddSeconds(165)
                        do {
                            $remaining=[int][Math]::Ceiling(($consentBy-[datetime]::UtcNow).TotalSeconds)
                            if ($remaining -le 0) {throw 'User selection of the dedicated test player was not observed in time.'}
                            $scopeNotice=Read-PhoneLine $remaining
                            if ($null -eq $scopeNotice -or $scopeNotice -match 'interop=failed|INSTRUMENTATION_CODE:') {throw "Phone left before scoped selection. $scopeNotice"}
                            if ($scopeNotice -match '^INSTRUMENTATION_STATUS: capture_failure=[a-zA-Z0-9_-]+$') {Record $scopeNotice}
                            if ($scopeNotice -eq 'INSTRUMENTATION_STATUS: capture=scope_waiting_for_app_ui') {
                                Record 'PHONE_AUDIO_SCOPE_RETURN System selection completed. Opening the app-owned source selection.'
                                $null=& $Adb -t $Transport shell am start -W --activity-single-top --windowingMode 1 -n org.sonicroute.app/.MainActivity
                            }
                        } until ($scopeNotice -match '^INSTRUMENTATION_STATUS: capture=(?:explicit|verified)_fixture_app_selected$')
                    } elseif ($line -eq "CAPTURE_PACKAGE $CapturePackage") {
                        & $Adb -t $Transport shell run-as org.sonicroute.app test -f "cache/interop-$run.source.png"
                        if ($LASTEXITCODE -eq 0) {
                            $sourcePng=Join-Path $root 'phone-audio-source-search.png'
                            & $Adb -t $Transport exec-out run-as org.sonicroute.app cat "cache/interop-$run.source.png" > $sourcePng
                            $sourceBytes=[IO.File]::ReadAllBytes($sourcePng)
                            if ($LASTEXITCODE -or $sourceBytes.Length -lt 2048 -or [Convert]::ToHexString($sourceBytes,0,8) -ne '89504E470D0A1A0A') {throw 'Incomplete phone source search picture.'}
                            & $Adb -t $Transport shell run-as org.sonicroute.app rm "cache/interop-$run.source.png"
                        }
                        $null = & $Adb -t $Transport shell am start -W --grant-read-uri-permission -a android.intent.action.VIEW -d $captureUri -t audio/wav -n $component
                        if ($LASTEXITCODE -ne 0) { throw 'Unable to play the generated recording in the selected app.' }
                        $extraProcess.StandardInput.WriteLine('OWNED_WAV_OPENED')
                        $extraProcess.StandardInput.Flush()
                    }
                }
                if ($ConfirmFixtureFile -and $probe[1] -eq '--srap-live-files' -and $line -match '^FILES_OFFER name=(SonicRoute-transfer-[a-f0-9]{12}\.bin) bytes=1048593 sha256=[0-9A-F]{64}\.') {
                    $fileName = $Matches[1]
                    & $Adb -t $Transport shell run-as org.sonicroute.app touch "cache/interop-$run.$fileName"
                    if ($LASTEXITCODE -ne 0) { throw 'Unable to identify the generated fixture file to the test APK.' }
                }
                if ($probe[1] -eq '--srap-live-clipboard' -and $line -match '^CLIPBOARD_WATCH_READY ([a-f0-9]{32})$') {
                    $challenge = $Matches[1]
                    & $Adb -t $Transport shell run-as org.sonicroute.app touch "cache/interop-$run.clip-$challenge" "cache/interop-$run.clip-request"
                    if ($LASTEXITCODE -ne 0) { throw 'Unable to notify the foreground clipboard fixture.' }
                }
            }
            if (!$extraProcess.WaitForExit(7000) -or $extraProcess.ExitCode -ne 0) {
                Record $extraErrors.Result
                throw "Verification failed for $($probe[1])."
            }
        } finally {
            if (!$extraProcess.HasExited) { $extraProcess.Kill() }
            $extraProcess.Dispose()
        }
    }
    & $Adb -t $Transport shell run-as org.sonicroute.app touch "cache/interop-$run.done"
    if ($LASTEXITCODE -ne 0) { throw 'Unable to signal test completion.' }
    $result = $instrument.StandardOutput.ReadToEndAsync()
    if (!$instrument.WaitForExit(20000) -or $result.Result -notmatch 'INSTRUMENTATION_RESULT: interop=passed') {
        throw 'Android did not confirm the full peer lifecycle.'
    }
    if ($ClipboardChecks) {
        if ($result.Result -match 'INSTRUMENTATION_RESULT: clipboard=passed') { Record 'Android ClipboardManager confirmed the test text and restored the empty clipboard.' }
        elseif ($result.Result -match 'INSTRUMENTATION_RESULT: clipboard=skipped_nonempty') { Record 'SKIP phone clipboard already contained data. It was preserved.' }
        else { throw 'Phone clipboard verification or restoration was not observed.' }
    }
    if ($TemporaryMediaConsent) {
        if ($result.Result -notmatch 'INSTRUMENTATION_RESULT: media_sharing=(restored_off|preserved_on|untouched)') {throw 'The original phone media sharing setting was not confirmed.'}
        Record "Android confirmed the prior media sharing preference: $($Matches[1])."
        if ($MediaChecks) {
            if ($result.Result -notmatch 'INSTRUMENTATION_RESULT: remote_media=pause_and_resume_callbacks_confirmed') {throw 'The owned Windows playback callbacks were not confirmed.'}
            Record 'Android verified pause/play callbacks and resumed its test WAV.'
        }
    }
    if ($BackgroundDuringSoak) {
        if ($result.Result -notmatch 'INSTRUMENTATION_RESULT: soak_visibility=background_event_wait') {throw 'Android did not confirm its foreground window left focus and the pinned session remained connected.'}
        Record 'The Android Activity moved to the background and the fixture waited on a scoped file event.'
    }
    Record 'Android confirmed pairing, connection, and test cleanup.'
} finally {
    if ($server -and !$server.HasExited) { try { $null = Control 'exit' } catch { Write-Warning 'Isolated product exit failed.' } }
    if ($instrument -and !$instrument.HasExited) {
        $null = & $Adb -t $Transport shell run-as org.sonicroute.app touch "cache/interop-$run.done"
        if (!$CheckWifiReturn -and !$instrument.WaitForExit(12000)) {Write-Warning 'The phone fixture is still finishing its scoped cleanup.'}
    }
    if ($CapturePackage -and $instrument -and $instrument.HasExited) {
        foreach ($diagnostic in ($instrument.StandardOutput.ReadToEnd() -split '\r?\n')) {
            if ($diagnostic -match '^INSTRUMENTATION_(?:STATUS: (?:capture=[a-z_]+|capture_failure=[a-zA-Z0-9_-]+|peer=(?:connected|disconnected))|RESULT: (?:interop=[a-zA-Z0-9_-]+|shortMsg=Process crashed\.)|CODE: -?\d+)$') {
                Record $diagnostic
            }
        }
    }
    if ($uiWorker) {
        if (!$uiWorker.HasExited) {
            [IO.File]::WriteAllText((Join-Path $root 'ui-window.cancel'),'Host closed the capture interval.')
            $null=$uiWorker.WaitForExit(10000)
        }
        $uiWorker.Dispose()
    }
    if ($CheckWifiReturn -and $instrument -and !$restored) {
        $null = & $Adb -t $Transport shell run-as org.sonicroute.app touch "cache/interop-$run.done" 2>$null
    }
    if ($hostTest -and !$hostTest.HasExited) { $hostTest.Kill() }
    foreach ($child in @($hostTest, $server, $instrument)) { if ($child) { $child.Dispose() } }
    $rsa.Dispose()
}
