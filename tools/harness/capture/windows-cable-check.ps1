# Checks the virtual cable of a machine without Smalt: plays a quiet tone of 15 kHz on the default output, which has to
# be the cable, and records it with WASAPI from the loopback of that output and from the cable's input. A driver without
# its registry values records silence in the loopback, and one that converts the rate inside loses the tone's level.
# Nothing is kept; it prints the two levels and fails when they are not those of the tone.
$ErrorActionPreference = "Stop"
$state = & (Join-Path $PSScriptRoot "windows-audio-state.ps1") | ConvertFrom-Json
$output = $state.devices | Where-Object { $_.direction -eq "output" -and ($_.defaults -band 1) }
$cable = $state.devices | Where-Object { $_.name -like "CABLE Output*" } | Select-Object -First 1
if ($null -eq $output -or $output.name -notlike "*VB-Audio*" -or $null -eq $cable) { throw "CABLE CHECK: the default output is no virtual cable: $($output.name)" }
Add-Type -TypeDefinition @'
using System; using System.IO; using System.Media; using System.Runtime.InteropServices; using System.Threading;
namespace SmaltCable {
  [ComImport, Guid("BCDE0395-E52F-467C-8E3D-C4579291692E")] class DeviceEnumerator { }
  [ComImport, Guid("A95664D2-9614-4F35-A746-DE8DB63617E6"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)] interface IMMDeviceEnumerator {
    void Enum(int flow, int mask, IntPtr devices); void GetDefault(int flow, int role, IntPtr device); void GetDevice([MarshalAs(UnmanagedType.LPWStr)] string id, out IMMDevice device); }
  [ComImport, Guid("D666063F-1587-4E43-81F1-B948E807363F"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)] interface IMMDevice {
    void Activate(ref Guid iid, int context, IntPtr parameters, [MarshalAs(UnmanagedType.IUnknown)] out object instance); }
  [ComImport, Guid("1CB9AD4C-DBFA-4C32-B178-C2F568A703B2"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)] interface IAudioClient {
    void Initialize(int mode, int flags, long duration, long period, IntPtr format, IntPtr session); void GetBufferSize(out int n); void GetLatency(out long l);
    void GetPadding(out int n); [PreserveSig] int IsSupported(int m, IntPtr f, IntPtr c); void GetMixFormat(out IntPtr format); void GetPeriod(out long a, out long b);
    void Start(); void Stop(); void Reset(); void SetEvent(IntPtr e); void GetService(ref Guid iid, [MarshalAs(UnmanagedType.IUnknown)] out object service); }
  [ComImport, Guid("C8ADBD64-E71E-48A0-A4DE-185C395CD317"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)] interface IAudioCaptureClient {
    void GetBuffer(out IntPtr data, out int frames, out int flags, IntPtr position, IntPtr time); void ReleaseBuffer(int frames); void GetNextPacketSize(out int frames); }
  public static class Cable {
    /// Returns the level of the first channel in decibels of full scale, over the middle of two seconds.
    static double Record(string id, bool loopback) {
      IMMDevice device; ((IMMDeviceEnumerator) new DeviceEnumerator()).GetDevice(id, out device);
      var iid = typeof(IAudioClient).GUID; object made; device.Activate(ref iid, 23, IntPtr.Zero, out made); var client = (IAudioClient) made;
      IntPtr format; client.GetMixFormat(out format); int channels = Marshal.ReadInt16(format, 2), rate = Marshal.ReadInt32(format, 4), bits = Marshal.ReadInt16(format, 14);
      if (bits != 32) throw new Exception("CABLE CHECK: the engine mixes no floats");
      client.Initialize(0, loopback ? 0x20000 : 0, 10000000, 0, format, IntPtr.Zero);
      iid = typeof(IAudioCaptureClient).GUID; object service; client.GetService(ref iid, out service); var capture = (IAudioCaptureClient) service;
      client.Start(); double energy = 0; long count = 0, seen = 0; var one = new float[1]; var until = DateTime.UtcNow.AddSeconds(2);
      while (DateTime.UtcNow < until) { int next; capture.GetNextPacketSize(out next); if (next == 0) { Thread.Sleep(5); continue; }
        IntPtr data; int frames, flags; capture.GetBuffer(out data, out frames, out flags, IntPtr.Zero, IntPtr.Zero);
        for (int f = 0; f < frames; f++, seen++) { if (seen < rate / 2) continue; count++; if ((flags & 2) != 0) continue; Marshal.Copy(IntPtr.Add(data, f * channels * 4), one, 0, 1); energy += (double) one[0] * one[0]; }
        capture.ReleaseBuffer(frames); }
      client.Stop(); Marshal.FreeCoTaskMem(format); return count == 0 ? -200 : 10 * Math.Log10(energy / count + 1e-20); }
    static double Heard(string end, string id, bool loopback) {
      try { return Record(id, loopback); }
      catch (UnauthorizedAccessException) { throw new Exception("CABLE CHECK: Windows denies " + end + " of the cable: the policy LetAppsAccessMicrophone has to be written first"); }
      catch (Exception e) { throw new Exception("CABLE CHECK: " + end + " of the cable does not open: " + e.Message, e); } }
    public static double[] Levels(string output, string input) {
      var wave = new MemoryStream(); var writer = new BinaryWriter(wave); int frames = 48000 * 6;
      writer.Write(new[] {'R','I','F','F'}); writer.Write(36 + frames * 4); writer.Write(new[] {'W','A','V','E','f','m','t',' '}); writer.Write(16);
      writer.Write((short) 1); writer.Write((short) 2); writer.Write(48000); writer.Write(192000); writer.Write((short) 4); writer.Write((short) 16);
      writer.Write(new[] {'d','a','t','a'}); writer.Write(frames * 4);
      for (int f = 0; f < frames; f++) { var sample = (short) (3277 * Math.Sin(2 * Math.PI * 15000 * f / 48000.0)); writer.Write(sample); writer.Write(sample); }
      writer.Flush(); wave.Position = 0;
      using (var player = new SoundPlayer(wave)) { player.Play(); Thread.Sleep(500); try { return new[] { Heard("the loopback", output, true), Heard("the input", input, false) }; } finally { player.Stop(); } } }
  }
}
'@
$levels = [SmaltCable.Cable]::Levels($output.id, $cable.id)
Write-Output ("tone of -23.0 dB: {0:F1} dB in the loopback of {1}, {2:F1} dB in {3}" -f $levels[0], $output.name, $levels[1], $cable.name)
if ($levels[0] -lt -60) { throw "CABLE CHECK: the loopback of the cable is silent; the driver did not take VBAudioCableWDM_LoopBack" }
if ([Math]::Abs($levels[1] - $levels[0]) -gt 0.5) { throw "CABLE CHECK: the cable changes the tone's level: it converts the rate inside, and did not take VBAudioCableWDM_SR" }
