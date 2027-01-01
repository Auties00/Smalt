# print-window.ps1 <title> <pictures> : copies the clock window of the harness with PrintWindow, as often as Smalt does, without Smalt,
# and counts the pictures that mix two paintings of the window: TORN <how many> of <pictures>, by <the milliseconds between them>
param([string] $title, [int] $pictures = 300)
Add-Type -TypeDefinition @'
using System;
using System.Collections.Generic;
using System.Runtime.InteropServices;
using System.Threading;
public static class Printed {
    [DllImport("user32.dll", CharSet = CharSet.Unicode)] static extern IntPtr FindWindow(string kind, string title);
    [DllImport("user32.dll")] static extern bool PrintWindow(IntPtr window, IntPtr dc, uint flags);
    [DllImport("user32.dll")] static extern bool GetWindowRect(IntPtr window, int[] rect);
    [DllImport("gdi32.dll")] static extern IntPtr CreateCompatibleDC(IntPtr dc);
    [DllImport("gdi32.dll")] static extern IntPtr SelectObject(IntPtr dc, IntPtr item);
    [DllImport("gdi32.dll")] static extern bool GdiFlush();
    [DllImport("gdi32.dll")] static extern IntPtr CreateDIBSection(IntPtr dc, byte[] header, uint usage, out IntPtr bits, IntPtr section, uint offset);
    static long Time(int[] pixels, int width, int row, bool inverse) {
        long value = 0;
        for (int bit = 0; bit < 24; bit++) if (((pixels[row * width + (2 * bit + 1) * width / 48] & 0xFF) > 128) != inverse) value |= 1L << bit;
        return value;
    }
    public static string Count(string title, int pictures) {
        IntPtr window = FindWindow(null, title);
        if (window == IntPtr.Zero) return "no window " + title;
        int[] rect = new int[4]; GetWindowRect(window, rect);
        int width = rect[2] - rect[0], height = rect[3] - rect[1];
        byte[] header = new byte[40];
        BitConverter.GetBytes(40).CopyTo(header, 0); BitConverter.GetBytes(width).CopyTo(header, 4); BitConverter.GetBytes(-height).CopyTo(header, 8);
        header[12] = 1; header[14] = 32;
        IntPtr dc = CreateCompatibleDC(IntPtr.Zero), bits;
        SelectObject(dc, CreateDIBSection(dc, header, 0, out bits, IntPtr.Zero, 0));
        int[] pixels = new int[width * height];
        List<long> apart = new List<long>(); int refused = 0;
        for (int picture = 0; picture < pictures; picture++) {
            if (!PrintWindow(window, dc, 2)) refused++;
            GdiFlush(); Marshal.Copy(bits, pixels, 0, pixels.Length);
            long least = long.MaxValue, most = 0;
            for (int row = 0; row < height / 3; row++) {
                long time = Time(pixels, width, row, row >= height / 6);
                least = Math.Min(least, time); most = Math.Max(most, time);
            }
            if (most != least) apart.Add(most - least);
            Thread.Sleep(33);
        }
        return "TORN " + apart.Count + " of " + pictures + ", by " + string.Join(" ", apart) + " ms, refused " + refused;
    }
}
'@
[Printed]::Count($title, $pictures)
