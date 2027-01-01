// How late a hosted Mac shows what is painted, seen without Smalt: captures the display with ScreenCaptureKit itself and
// prints for each new picture when it arrives, how old the time painted in the test window is then, and how old it is by
// the picture's own stamp, in milliseconds.
// screen-age.swift <x> <y> <width> <height> <pictures a second> <seconds>
import CoreMedia
import CoreVideo
import Foundation
import ScreenCaptureKit

let numbers = CommandLine.arguments.dropFirst().map { Int($0)! }
let area = CGRect(x: numbers[0], y: numbers[1], width: numbers[2], height: numbers[3])

final class Reader: NSObject, SCStreamOutput {
    func stream(_ stream: SCStream, didOutputSampleBuffer sample: CMSampleBuffer, of type: SCStreamOutputType) {
        guard type == .screen, let image = CMSampleBufferGetImageBuffer(sample) else { return }
        CVPixelBufferLockBaseAddress(image, .readOnly)
        defer { CVPixelBufferUnlockBaseAddress(image, .readOnly) }
        let width = CVPixelBufferGetWidth(image), height = CVPixelBufferGetHeight(image), row = CVPixelBufferGetBytesPerRow(image)
        let pixels = CVPixelBufferGetBaseAddress(image)!.assumingMemoryBound(to: UInt8.self)
        var time = 0
        for bit in 0..<24 {
            let x = (2 * bit + 1) * width / 48
            let set = Int(pixels[height / 12 * row + 4 * x]), inverse = Int(pixels[height / 4 * row + 4 * x])
            if abs(set - inverse) < 150 { return }
            if set > inverse { time |= 1 << bit }
        }
        // the clock of the JVM's System.nanoTime
        let now = Int(clock_gettime_nsec_np(CLOCK_UPTIME_RAW) / 1_000_000)
        // the stamp is on that clock too
        let stamp = Int(CMTimeGetSeconds(CMSampleBufferGetPresentationTimeStamp(sample)) * 1_000)
        // a stamp may lie a little before the painting
        print("AGE \(now) \((now - time) & 0xFFFFFF) \(((stamp - time + 0x800000) & 0xFFFFFF) - 0x800000)")
    }
}

let reader = Reader()
var stream: SCStream?
Task {
    do {
        let content = try await SCShareableContent.excludingDesktopWindows(false, onScreenWindowsOnly: true)
        let options = SCStreamConfiguration()
        options.sourceRect = area
        options.width = numbers[2]
        options.height = numbers[3]
        options.showsCursor = false
        options.pixelFormat = kCVPixelFormatType_32BGRA
        options.minimumFrameInterval = CMTime(value: 1, timescale: CMTimeScale(numbers[4]))
        let display = content.displays.first { $0.displayID == CGMainDisplayID() } ?? content.displays[0]
        let running = SCStream(filter: SCContentFilter(display: display, excludingWindows: []), configuration: options, delegate: nil)
        stream = running
        try running.addStreamOutput(reader, type: .screen, sampleHandlerQueue: DispatchQueue(label: "pictures"))
        try await running.startCapture()
        try await Task.sleep(nanoseconds: UInt64(numbers[5]) * 1_000_000_000)
        try await running.stopCapture()
        exit(0)
    } catch {
        print("FAILED \(error)")
        exit(1)
    }
}
dispatchMain()
