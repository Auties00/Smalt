// Whether a screen session of this Mac gets the sound of a program at all, seen without Smalt: captures the sound of the
// display, or of one window's program, with ScreenCaptureKit itself for some seconds, keeps none of it, and prints
// SOUND <frames> <loudest sample> <bursts>. A burst is sound after a hundredth of a second without any.
// screen-sound.swift <the window's number, or 0 for the display> <seconds>
import AVFoundation
import CoreMedia
import Foundation
import ScreenCaptureKit

let number = CGWindowID(CommandLine.arguments[1])!, seconds = UInt64(CommandLine.arguments[2])!

// sets CoreGraphics up, without which the filter of a window ends the program (CGS_REQUIRE_INIT)
_ = CGMainDisplayID()

final class Listener: NSObject, SCStreamOutput {
    var frames = 0, bursts = 0, quiet = 0
    var peak: Float = 0
    func stream(_ stream: SCStream, didOutputSampleBuffer sample: CMSampleBuffer, of type: SCStreamOutputType) {
        guard type == .audio else { return }
        try? sample.withAudioBufferList { list, _ in
            guard let first = list.first, let data = first.mData else { return }
            // the samples of one channel after another, or side by side
            let step = max(1, Int(first.mNumberChannels)), count = Int(first.mDataByteSize) / 4 / step
            let samples = data.assumingMemoryBound(to: Float.self)
            for at in 0..<count {
                let sound = abs(samples[at * step])
                peak = max(peak, sound)
                if sound < 1e-3 { quiet += 1 } else { if quiet > 480 { bursts += 1 }; quiet = 0 }
            }
            frames += count
        }
    }
}

let listener = Listener()
let queue = DispatchQueue(label: "sound")
var stream: SCStream?
Task {
    do {
        let content = try await SCShareableContent.excludingDesktopWindows(false, onScreenWindowsOnly: true)
        let options = SCStreamConfiguration()
        options.capturesAudio = true
        options.sampleRate = 48_000
        options.channelCount = 2
        let filter: SCContentFilter
        if number == 0 {
            filter = SCContentFilter(display: content.displays.first { $0.displayID == CGMainDisplayID() } ?? content.displays[0], excludingWindows: [])
        } else {
            guard let window = content.windows.first(where: { $0.windowID == number }) else { print("FAILED no window \(number)"); exit(1) }
            filter = SCContentFilter(desktopIndependentWindow: window)
        }
        let running = SCStream(filter: filter, configuration: options, delegate: nil)
        stream = running
        // a stream without an output for its pictures complains in the log
        try running.addStreamOutput(listener, type: .screen, sampleHandlerQueue: queue)
        try running.addStreamOutput(listener, type: .audio, sampleHandlerQueue: queue)
        try await running.startCapture()
        try await Task.sleep(nanoseconds: seconds * 1_000_000_000)
        try await running.stopCapture()
        queue.sync { print("SOUND \(listener.frames) \(listener.peak) \(listener.bursts)") }
        exit(0)
    } catch {
        print("FAILED \(error)")
        exit(1)
    }
}
dispatchMain()
