# Installs VB-Audio Virtual Cable (a render endpoint "CABLE Input" looped back to a capture endpoint "CABLE Output")
# on a Windows runner, which has no audio endpoint of its own, and starts the audio services. The driver pack and
# Microsoft's devcon tool are downloaded and pinned by SHA-256 (VB-CABLE is donationware: it is downloaded at CI
# time, never committed). The method is the one of LABSN/sound-ci-helpers and Mozilla cubeb's CI.
# -TwoOutputs installs the newer pack, whose driver has a second render endpoint, "CABLE In 16ch", for the live checks
# of the harness; its inf and catalog are those of Windows 10. -Remove takes the driver installed before away again, with
# its package, so that the other pack can follow.
param([switch] $TwoOutputs, [switch] $Remove)
$ErrorActionPreference = "Stop"
Set-StrictMode -Version 2.0

if ($Remove) {
    if ($env:GITHUB_ACTIONS -ne "true") { throw "this machine must not be changed" }
    $packages = @(Get-CimInstance Win32_PnPSignedDriver | Where-Object { $_.HardWareID -eq "VBAudioVACWDM" } | ForEach-Object { $_.InfName } | Sort-Object -Unique)
    & (Join-Path $env:RUNNER_TEMP "vbcable\devcon.exe") remove "VBAudioVACWDM"
    foreach ($package in $packages) { & pnputil.exe /delete-driver $package /uninstall /force }
    Remove-Item -Recurse -Force (Join-Path $env:RUNNER_TEMP "vbcable")
    $global:LASTEXITCODE = 0
    return
}

$driverUrl = "https://download.vb-audio.com/Download_CABLE/VBCABLE_Driver_Pack43.zip"
$driverSha256 = "66fd0a4d9f4896ff41632b7e3d53892c085c4561f53e8ae8d0f0bc10eedd1cdd"
$inf = "vbMmeCable64_win7.inf"
$cat = "vbaudio_cable64_win7.cat"
if ($TwoOutputs) {
    if ($env:GITHUB_ACTIONS -ne "true") { throw "this machine must not be changed" }
    $driverUrl = "https://download.vb-audio.com/Download_CABLE/VBCABLE_Driver_Pack45.zip"
    $driverSha256 = "b950e39f01af1d04ea623c8f6d8eb9b6ea5c477c637295fabf20631c85116bfb"
    $inf = "vbMmeCable64_win10.inf"
    $cat = "vbaudio_cable64_win10.cat"
    # what VB-Audio's own set-up writes and devcon does not: the driver reads its inner rate here, and without LoopBack
    # the engine's loopback of its outputs records silence
    New-Item -Force -Path "HKLM:\SOFTWARE\VB-Audio\Cable" | Out-Null
    foreach ($value in @{ VBAudioCableWDM_SR = 48000; VBAudioCableWDM_Latency = 7168; VBAudioCableWDM_LoopBack = 1 }.GetEnumerator()) {
        New-ItemProperty -Force -Path "HKLM:\SOFTWARE\VB-Audio\Cable" -Name $value.Key -Value $value.Value -PropertyType DWord | Out-Null
    }
}
$devconUrl = "https://github.com/LABSN/sound-ci-helpers/raw/20a2b9bbd21fd005d8fe89933901506dba84ea4e/windows/devcon.exe"
$devconSha256 = "97cff42f8c0fe4fbdf991273159516bf78090625a933c3983ebd6f62284e329a"

$work = Join-Path $env:RUNNER_TEMP "vbcable"
New-Item -ItemType Directory -Force -Path $work | Out-Null

function Get-Pinned([string] $Url, [string] $Sha256, [string] $Path) {
    for ($attempt = 1; $attempt -le 4; $attempt++) {
        try {
            Invoke-WebRequest -Uri $Url -OutFile $Path -UseBasicParsing
            break
        } catch {
            if ($attempt -eq 4) { throw }
            Start-Sleep -Seconds (10 * $attempt)
        }
    }
    $actual = (Get-FileHash -Algorithm SHA256 -Path $Path).Hash.ToLowerInvariant()
    if ($actual -ne $Sha256) {
        throw "$Url has SHA-256 $actual, expected $Sha256"
    }
}

$zip = Join-Path $work "driver.zip"
$devcon = Join-Path $work "devcon.exe"
Get-Pinned $driverUrl $driverSha256 $zip
Get-Pinned $devconUrl $devconSha256 $devcon

$driver = Join-Path $work "driver"
Expand-Archive -Force -LiteralPath $zip -DestinationPath $driver

# Trust the driver's signer so that devcon installs it without a prompt.
$catalog = Join-Path $driver $cat
$signature = Get-AuthenticodeSignature -FilePath $catalog
if ($null -eq $signature.SignerCertificate) {
    throw "no signer certificate on $catalog"
}
$certificate = Join-Path $work "vbcable.cer"
[System.IO.File]::WriteAllBytes($certificate,
    $signature.SignerCertificate.Export([System.Security.Cryptography.X509Certificates.X509ContentType]::Cert))
& certutil.exe -addstore -f "TrustedPublisher" $certificate
if ($LASTEXITCODE -ne 0) { throw "certutil failed with $LASTEXITCODE" }

& $devcon install (Join-Path $driver $inf) "VBAudioVACWDM"
if ($LASTEXITCODE -ne 0) { throw "devcon failed with $LASTEXITCODE" }

foreach ($service in "AudioEndpointBuilder", "Audiosrv") {
    Set-Service -Name $service -StartupType Automatic
    Start-Service -Name $service
}
Start-Sleep -Seconds 5
Get-CimInstance Win32_SoundDevice | Format-Table -AutoSize Name, Status
