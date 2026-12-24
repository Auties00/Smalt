# Prints the state of every active audio endpoint of Windows as JSON, read from the Core Audio interfaces without
# Smalt: the device, whether it is a default, its volume, mute and mix format; and the streams that play right now.
$ErrorActionPreference = "Stop"
Add-Type -TypeDefinition @'
using System; using System.Collections.Generic; using System.Globalization; using System.Runtime.InteropServices; using System.Text;
namespace SmaltHarness {
  [ComImport, Guid("BCDE0395-E52F-467C-8E3D-C4579291692E")] class DeviceEnumerator { }
  [ComImport, Guid("A95664D2-9614-4F35-A746-DE8DB63617E6"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)] interface IMMDeviceEnumerator {
    [PreserveSig] int EnumAudioEndpoints(int flow, int mask, out IMMDeviceCollection devices);
    [PreserveSig] int GetDefaultAudioEndpoint(int flow, int role, out IMMDevice device); }
  [ComImport, Guid("0BD7A1BE-7A1A-44DB-8397-CC5392387B5E"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)] interface IMMDeviceCollection {
    void GetCount(out int count); void Item(int index, out IMMDevice device); }
  [ComImport, Guid("D666063F-1587-4E43-81F1-B948E807363F"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)] interface IMMDevice {
    [PreserveSig] int Activate(ref Guid iid, int context, IntPtr parameters, [MarshalAs(UnmanagedType.IUnknown)] out object instance);
    void OpenPropertyStore(int access, out IPropertyStore store); void GetId([MarshalAs(UnmanagedType.LPWStr)] out string id); void GetState(out int state); }
  [StructLayout(LayoutKind.Sequential)] struct PropertyKey { public Guid Id; public int Number; }
  [StructLayout(LayoutKind.Explicit, Size = 24)] struct Variant { [FieldOffset(0)] public short Type; [FieldOffset(8)] public IntPtr Pointer; }
  [ComImport, Guid("886D8EEB-8CF2-4446-8D02-CDBA1DBDCF99"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)] interface IPropertyStore {
    void GetCount(out int count); void GetAt(int index, out PropertyKey key); void GetValue(ref PropertyKey key, out Variant value); }
  [ComImport, Guid("5CDF2C82-841E-4546-9722-0CF74078229A"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)] interface IAudioEndpointVolume {
    void Register(IntPtr n); void Unregister(IntPtr n); void GetChannelCount(out int n); void SetLevel(float db, IntPtr c); void SetScalar(float v, IntPtr c);
    void GetLevel(out float db); void GetScalar(out float v); void SetChannelLevel(int n, float db, IntPtr c); void SetChannelScalar(int n, float v, IntPtr c);
    void GetChannelLevel(int n, out float db); void GetChannelScalar(int n, out float v); void SetMute(int m, IntPtr c); void GetMute(out int m); }
  [ComImport, Guid("1CB9AD4C-DBFA-4C32-B178-C2F568A703B2"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)] interface IAudioClient {
    void Initialize(int m, int f, long d, long p, IntPtr w, IntPtr s); void GetBufferSize(out int n); void GetLatency(out long l); void GetPadding(out int n);
    [PreserveSig] int IsSupported(int m, IntPtr f, IntPtr c); void GetMixFormat(out IntPtr f); }
  [ComImport, Guid("77AA99A0-1BD6-484F-8BC7-2C654C9A9B6F"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)] interface IAudioSessionManager2 {
    void GetSession(IntPtr g, int f, IntPtr s); void GetVolume(IntPtr g, int f, IntPtr v); void GetEnumerator(out IAudioSessionEnumerator sessions); }
  [ComImport, Guid("E2F5BB11-0570-40CA-ACDD-3AA01277DEE8"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)] interface IAudioSessionEnumerator {
    void GetCount(out int n); void GetSession(int n, [MarshalAs(UnmanagedType.IUnknown)] out object session); }
  [ComImport, Guid("BFB7FF88-7239-4FC9-8FA2-07C950BE9C6D"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)] interface IAudioSessionControl2 {
    void GetState(out int s); void GetName(IntPtr n); void SetName(IntPtr n, IntPtr c); void GetIcon(IntPtr n); void SetIcon(IntPtr n, IntPtr c); void GetGroup(IntPtr g);
    void SetGroup(IntPtr g, IntPtr c); void Register(IntPtr n); void Unregister(IntPtr n); void GetIdentifier(IntPtr n); void GetInstance(IntPtr n);
    [PreserveSig] int GetProcessId(out int pid); }
  [ComImport, Guid("C02216F6-8C67-4B5B-9D00-D008E73E0064"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)] interface IAudioMeterInformation { void GetPeak(out float peak); }
  public static class State {
    static object Activate(IMMDevice device, Type type) { var iid = type.GUID; object o; return device.Activate(ref iid, 23, IntPtr.Zero, out o) == 0 ? o : null; }
    static string Text(string value) { return "\"" + value.Replace("\\", "\\\\").Replace("\"", "\\\"") + "\""; }
    public static string Read() {
      var all = (IMMDeviceEnumerator) new DeviceEnumerator(); var devices = new List<string>(); var streams = new List<string>(); var c = CultureInfo.InvariantCulture;
      for (int flow = 0; flow < 2; flow++) {
        var defaults = new string[3];
        for (int role = 0; role < 3; role++) { IMMDevice d; if (all.GetDefaultAudioEndpoint(flow, role, out d) == 0) d.GetId(out defaults[role]); }
        IMMDeviceCollection list; all.EnumAudioEndpoints(flow, 1, out list); int count; list.GetCount(out count);
        for (int i = 0; i < count; i++) {
          IMMDevice d; list.Item(i, out d); string id; d.GetId(out id); IPropertyStore store; d.OpenPropertyStore(0, out store);
          var key = new PropertyKey { Id = new Guid("A45C254E-DF1C-4EFD-8020-67D146A850E0"), Number = 14 }; Variant name; store.GetValue(ref key, out name);
          var volume = (IAudioEndpointVolume) Activate(d, typeof(IAudioEndpointVolume)); float level; int mute; volume.GetScalar(out level); volume.GetMute(out mute);
          var client = (IAudioClient) Activate(d, typeof(IAudioClient)); IntPtr f; client.GetMixFormat(out f);
          int channels = Marshal.ReadInt16(f, 2), rate = Marshal.ReadInt32(f, 4), bits = Marshal.ReadInt16(f, 14); Marshal.FreeCoTaskMem(f);
          var roles = 0; for (int role = 0; role < 3; role++) if (id == defaults[role]) roles |= 1 << role;
          devices.Add("{\"id\":" + Text(id) + ",\"name\":" + Text(Marshal.PtrToStringUni(name.Pointer)) + ",\"direction\":" + (flow == 0 ? "\"output\"" : "\"input\"")
            + ",\"defaults\":" + roles + ",\"volume\":" + level.ToString("R", c) + ",\"muted\":" + (mute != 0 ? "true" : "false") + ",\"rate\":" + rate + ",\"channels\":" + channels + ",\"bits\":" + bits + "}");
          var manager = (IAudioSessionManager2) Activate(d, typeof(IAudioSessionManager2)); if (manager == null || flow != 0) continue;
          IAudioSessionEnumerator sessions; manager.GetEnumerator(out sessions); int n; sessions.GetCount(out n);
          for (int s = 0; s < n; s++) { object o; sessions.GetSession(s, out o); int state, pid; ((IAudioSessionControl2) o).GetState(out state); ((IAudioSessionControl2) o).GetProcessId(out pid);
            float peak; ((IAudioMeterInformation) o).GetPeak(out peak); if (state == 1 && peak > 0) streams.Add("{\"device\":" + Text(id) + ",\"pid\":" + pid + ",\"peak\":" + peak.ToString("R", c) + "}"); }
        }
      }
      return "{\"devices\":[" + string.Join(",", devices) + "],\"streams\":[" + string.Join(",", streams) + "]}";
    }
  }
}
'@
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
[SmaltHarness.State]::Read()
