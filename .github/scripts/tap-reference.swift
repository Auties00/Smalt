// A process tap recorder written only against Apple's APIs, the reference of the tap soak (.github/workflows/tap-soak.yml):
// whether a tap's stream starts late, or goes silent after a jump of its sample time, on the runner without Smalt. Each
// session starts a HAL client that plays a sine on the device, creates a private tap of the device's first output stream
// (every process but none, as CoreAudioTap creates it) and a private aggregate holding it (plain: the tap alone; clock:
// the device as the aggregate's clock; main: the device as its main and only sub-device), asks for 480-frame periods,
// starts the aggregate's I/O for three seconds, and reports when the first callback and the first block that is not
// silence came after the start, the silent callbacks after that block, the jumps of the input's sample time and the
// longest gap between callbacks.
//
// Usage: tap-reference <device name part> <sessions> <plain|clock|main>
import AudioToolbox
import CoreAudio
import Foundation

func fail(_ message: String) -> Never {
    FileHandle.standardError.write((message + "\n").data(using: .utf8)!)
    exit(1)
}

func check(_ status: OSStatus, _ operation: String) {
    if status != noErr {
        fail("\(operation) failed: \(status)")
    }
}

func address(_ selector: AudioObjectPropertySelector, _ scope: AudioObjectPropertyScope = kAudioObjectPropertyScopeGlobal)
    -> AudioObjectPropertyAddress {
    AudioObjectPropertyAddress(mSelector: selector, mScope: scope, mElement: kAudioObjectPropertyElementMain)
}

func stringProperty(_ object: AudioObjectID, _ selector: AudioObjectPropertySelector) -> String {
    var where_ = address(selector)
    var value: Unmanaged<CFString>?
    var size = UInt32(MemoryLayout<Unmanaged<CFString>?>.size)
    guard AudioObjectGetPropertyData(object, &where_, 0, nil, &size, &value) == noErr, let string = value else {
        return ""
    }
    return string.takeRetainedValue() as String
}

func device(named part: String) -> (AudioObjectID, String) {
    var where_ = address(kAudioHardwarePropertyDevices)
    var size: UInt32 = 0
    let system = AudioObjectID(kAudioObjectSystemObject)
    check(AudioObjectGetPropertyDataSize(system, &where_, 0, nil, &size), "AudioObjectGetPropertyDataSize(devices)")
    var devices = [AudioObjectID](repeating: 0, count: Int(size) / MemoryLayout<AudioObjectID>.size)
    check(AudioObjectGetPropertyData(system, &where_, 0, nil, &size, &devices), "AudioObjectGetPropertyData(devices)")
    for device in devices where stringProperty(device, kAudioObjectPropertyName).contains(part) {
        return (device, stringProperty(device, kAudioDevicePropertyDeviceUID))
    }
    fail("no device named \(part)")
}

func nanos() -> UInt64 {
    DispatchTime.now().uptimeNanoseconds
}

/// What the I/O blocks of one session saw, written on the I/O threads and read after they stopped.
final class Session: @unchecked Sendable {
    var started: UInt64 = 0
    var firstCallback: UInt64 = 0
    var lastCallback: UInt64 = 0
    var firstSound: UInt64 = 0
    var callbacks = 0
    var silentAfterSound = 0
    var longestGap: UInt64 = 0
    var nextSampleTime: Double = -1
    var jumps = 0
    var firstJumpBy: Double = 0
    var firstJumpAt = -1
    var played: Int64 = 0
}

let arguments = CommandLine.arguments
guard arguments.count == 4 else {
    fail("usage: tap-reference <device name part> <sessions> <plain|clock|main>")
}
let (output, uid) = device(named: arguments[1])
let sessions = max(1, Int(arguments[2]) ?? 10)
let variant = arguments[3]
var rateValue = Float64(48_000)
var rateAddress = address(kAudioDevicePropertyNominalSampleRate)
var rateSize = UInt32(MemoryLayout<Float64>.size)
check(AudioObjectGetPropertyData(output, &rateAddress, 0, nil, &rateSize, &rateValue), "AudioObjectGetPropertyData(rate)")
let rate = rateValue
var late = 0
var silent = 0
var dropouts = 0
var noCallback = 0
for index in 1...sessions {
    let session = Session()
    // the player: a HAL client of the device that plays a 440 Hz sine on every channel
    var player: AudioDeviceIOProcID?
    check(AudioDeviceCreateIOProcIDWithBlock(&player, output, nil) { _, _, _, outputData, _ in
        let buffers = UnsafeMutableAudioBufferListPointer(outputData)
        var frames = 0
        for buffer in buffers {
            guard let data = buffer.mData else { continue }
            let channels = Int(buffer.mNumberChannels)
            frames = Int(buffer.mDataByteSize) / (4 * max(1, channels))
            let samples = data.assumingMemoryBound(to: Float.self)
            for frame in 0..<frames {
                let value = Float(0.3 * sin(2 * Double.pi * 440 * Double(session.played + Int64(frame)) / rate))
                for channel in 0..<channels {
                    samples[frame * channels + channel] = value
                }
            }
        }
        session.played += Int64(frames)
    }, "AudioDeviceCreateIOProcIDWithBlock(player)")
    check(AudioDeviceStart(output, player), "AudioDeviceStart(player)")
    // the tap of every process on the device's first output stream
    let description = CATapDescription()
    description.name = "tap-reference-\(index)"
    description.processes = []
    description.isExclusive = true
    description.isPrivate = true
    description.deviceUID = uid
    description.stream = 0
    var tap = AudioObjectID(kAudioObjectUnknown)
    check(AudioHardwareCreateProcessTap(description, &tap), "AudioHardwareCreateProcessTap")
    let subTap: [String: Any] = [kAudioSubTapUIDKey: description.uuid.uuidString, kAudioSubTapDriftCompensationKey: true]
    var aggregateDescription: [String: Any] = [
        kAudioAggregateDeviceNameKey: "tap-reference-\(index)",
        kAudioAggregateDeviceUIDKey: UUID().uuidString,
        kAudioAggregateDeviceIsPrivateKey: true,
        kAudioAggregateDeviceTapAutoStartKey: true,
        kAudioAggregateDeviceTapListKey: [subTap],
    ]
    if variant == "clock" {
        aggregateDescription[kAudioAggregateDeviceClockDeviceKey] = uid
    } else if variant == "main" {
        aggregateDescription[kAudioAggregateDeviceMainSubDeviceKey] = uid
        aggregateDescription[kAudioAggregateDeviceIsStackedKey] = false
        aggregateDescription[kAudioAggregateDeviceSubDeviceListKey] = [[kAudioSubDeviceUIDKey: uid]]
    }
    var aggregate = AudioObjectID(kAudioObjectUnknown)
    check(AudioHardwareCreateAggregateDevice(aggregateDescription as CFDictionary, &aggregate), "AudioHardwareCreateAggregateDevice")
    var period = UInt32(480)
    var periodAddress = address(kAudioDevicePropertyBufferFrameSize)
    _ = AudioObjectSetPropertyData(aggregate, &periodAddress, 0, nil, UInt32(MemoryLayout<UInt32>.size), &period)
    var recorder: AudioDeviceIOProcID?
    check(AudioDeviceCreateIOProcIDWithBlock(&recorder, aggregate, nil) { _, inputData, inputTime, _, _ in
        let now = nanos()
        if session.firstCallback == 0 {
            session.firstCallback = now
        } else if now - session.lastCallback > session.longestGap {
            session.longestGap = now - session.lastCallback
        }
        session.lastCallback = now
        session.callbacks += 1
        // the tap's buffer is the last one, after those of a sub-device
        guard let buffer = UnsafeMutableAudioBufferListPointer(UnsafeMutablePointer(mutating: inputData)).last,
              let data = buffer.mData else { return }
        let count = Int(buffer.mDataByteSize) / 4
        let samples = data.assumingMemoryBound(to: Float.self)
        var peak: Float = 0
        for i in 0..<count {
            peak = max(peak, abs(samples[i]))
        }
        if inputTime.pointee.mFlags.contains(.sampleTimeValid) {
            let sampleTime = inputTime.pointee.mSampleTime
            if session.nextSampleTime >= 0 && sampleTime != session.nextSampleTime {
                session.jumps += 1
                if session.firstJumpAt < 0 {
                    session.firstJumpAt = session.callbacks - 1
                    session.firstJumpBy = sampleTime - session.nextSampleTime
                }
            }
            session.nextSampleTime = sampleTime + Double(count / max(1, Int(buffer.mNumberChannels)))
        }
        if peak >= 0.001 {
            if session.firstSound == 0 {
                session.firstSound = now
            }
        } else if session.firstSound != 0 {
            session.silentAfterSound += 1
        }
    }, "AudioDeviceCreateIOProcIDWithBlock(recorder)")
    session.started = nanos()
    check(AudioDeviceStart(aggregate, recorder), "AudioDeviceStart(recorder)")
    Thread.sleep(forTimeInterval: 3)
    AudioDeviceStop(aggregate, recorder)
    AudioDeviceDestroyIOProcID(aggregate, recorder!)
    AudioHardwareDestroyAggregateDevice(aggregate)
    AudioHardwareDestroyProcessTap(tap)
    AudioDeviceStop(output, player)
    AudioDeviceDestroyIOProcID(output, player!)
    let first = session.firstCallback == 0 ? -1 : Double(session.firstCallback - session.started) / 1e6
    let sound = session.firstSound == 0 ? -1 : Double(session.firstSound - session.started) / 1e6
    var verdict = "ok"
    if session.firstCallback == 0 {
        noCallback += 1
        verdict = "NO CALLBACK"
    } else if session.firstSound == 0 {
        silent += 1
        verdict = "SILENT"
    } else if sound - first > 500 {
        late += 1
        verdict = "LATE"
    }
    if session.silentAfterSound > 0 {
        dropouts += 1
        verdict += " DROPOUT"
    }
    print(String(format: "reference session %ld (%@): first callback %.1f ms, first sound %.1f ms after the start, %ld callbacks, %ld silent after the first sound, longest gap %.1f ms, %ld sample time jumps (the first before callback %ld by %.0f frames): %@",
                 index, variant, first, sound, session.callbacks, session.silentAfterSound, Double(session.longestGap) / 1e6,
                 session.jumps, session.firstJumpAt, session.firstJumpBy, verdict))
    fflush(stdout)
    Thread.sleep(forTimeInterval: 0.3)
}
print("reference \(variant): \(sessions) sessions, \(late) first sound over 500 ms after the first callback, \(silent) silent for 3 s, \(noCallback) without a callback, \(dropouts) with silent callbacks after the first sound")
