# Changes the sound devices of a CI machine: change-windows.ps1 <verb> <name of the endpoint> [rate]. The verbs are
# default (for every role), disable, enable, rate (of the shared mode), restart (the audio service) and prepare (every endpoint at 48 kHz). It refuses
# to run anywhere but on a GitHub runner whose job allows it.
param([string] $Verb, [string] $Name, [int] $Rate = 0)
$ErrorActionPreference = "Stop"
if ($env:GITHUB_ACTIONS -ne "true" -or $env:SMALT_HARNESS_CHANGES_DEVICES -ne "true") { throw "this machine must not be changed" }
if ($Verb -eq "restart") { Restart-Service -Name Audiosrv -Force; Start-Sleep -Seconds 2; return }
$state = & (Join-Path $PSScriptRoot "windows-audio-state.ps1") | ConvertFrom-Json
# the state lists active endpoints only, so the one that was disabled is noted for the way back
$noted = Join-Path $env:RUNNER_TEMP "smalt-disabled-endpoint.txt"
if ($Verb -eq "enable" -and -not (Test-Path $noted)) { return }
$device = if ($Verb -eq "enable") { [pscustomobject] @{ id = Get-Content -Raw $noted } } else { $state.devices | Where-Object { $Verb -eq "prepare" -or $_.name -like "*$Name*" } | Select-Object -First 1 }
if ($null -eq $device) { throw "no endpoint $Name" }
# IPolicyConfig is not documented by Microsoft; it is what the sound settings use, and the only way to switch a default
Add-Type -TypeDefinition @'
using System; using System.Runtime.InteropServices;
namespace SmaltHarness {
  [ComImport, Guid("870af99c-171d-4f9e-af0d-e63df40c2bc9")] class PolicyConfigClient { }
  [ComImport, Guid("f8679f50-850a-41cf-9c72-430f290290c8"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)] interface IPolicyConfig {
    void GetMixFormat(IntPtr id, IntPtr f); [PreserveSig] int GetDeviceFormat([MarshalAs(UnmanagedType.LPWStr)] string id, int isDefault, out IntPtr format);
    void ResetDeviceFormat(IntPtr id); [PreserveSig] int SetDeviceFormat([MarshalAs(UnmanagedType.LPWStr)] string id, IntPtr endpoint, IntPtr mix);
    void GetPeriod(IntPtr a, int b, IntPtr c, IntPtr d); void SetPeriod(IntPtr a, IntPtr b); void GetShareMode(IntPtr a, IntPtr b); void SetShareMode(IntPtr a, IntPtr b);
    void GetValue(IntPtr a, IntPtr b, IntPtr c); void SetValue(IntPtr a, IntPtr b, IntPtr c);
    [PreserveSig] int SetDefaultEndpoint([MarshalAs(UnmanagedType.LPWStr)] string id, int role);
    [PreserveSig] int SetEndpointVisibility([MarshalAs(UnmanagedType.LPWStr)] string id, int visible); }
  public static class Policy {
    public static void Default(string id) { var policy = (IPolicyConfig) new PolicyConfigClient();
      for (int role = 0; role < 3; role++) Marshal.ThrowExceptionForHR(policy.SetDefaultEndpoint(id, role)); }
    public static void Show(string id, bool visible) { Marshal.ThrowExceptionForHR(((IPolicyConfig) new PolicyConfigClient()).SetEndpointVisibility(id, visible ? 1 : 0)); }
    public static void Rate(string id, int rate) { var policy = (IPolicyConfig) new PolicyConfigClient(); IntPtr format;
      Marshal.ThrowExceptionForHR(policy.GetDeviceFormat(id, 0, out format));
      Marshal.WriteInt32(format, 4, rate); Marshal.WriteInt32(format, 8, rate * Marshal.ReadInt16(format, 12));
      Marshal.ThrowExceptionForHR(policy.SetDeviceFormat(id, format, format)); Marshal.FreeCoTaskMem(format); }
  }
}
'@
switch ($Verb) {
    "default" { [SmaltHarness.Policy]::Default($device.id) }
    "rate" { [SmaltHarness.Policy]::Rate($device.id, $Rate) }
    # the virtual cable's input side starts at 44.1 kHz, and the driver converts badly between its two sides
    "prepare" { foreach ($each in $state.devices) { [SmaltHarness.Policy]::Rate($each.id, 48000) } }
    # as the sound settings do it; the device manager puts it off while the endpoint is in use
    "disable" {
        Set-Content -NoNewline -Path $noted -Value $device.id
        [SmaltHarness.Policy]::Show($device.id, $false)
        for ($wait = 0; $wait -lt 6; $wait++) {
            $active = (& (Join-Path $PSScriptRoot "windows-audio-state.ps1") | ConvertFrom-Json).devices
            if (-not ($active | Where-Object { $_.id -eq $device.id })) { return }
            Start-Sleep -Milliseconds 500
        }
        throw "STILL ACTIVE: Windows did not disable $Name"
    }
    "enable" {
        [SmaltHarness.Policy]::Show($device.id, $true)
        Remove-Item $noted
        Start-Sleep -Seconds 2
        [SmaltHarness.Policy]::Default($device.id)
    }
    default { throw "unknown verb $Verb" }
}
