// A process tap recorder written only against Apple's APIs, the reference of the tap soak (.github/workflows/tap-soak.yml):
// whether a tap's stream starts late, goes silent or slips after a jump of its sample time on the runner without Smalt.
// Each session starts a HAL client that plays a ramp on the device (0.1 to 0.5 over 4800 frames, then again, on every
// channel), creates a private tap of the device's first output stream (every process but none, as CoreAudioTap creates
// it) and a private aggregate holding it (plain: the tap alone; clock: the device as the aggregate's clock; main: the
// device as its main and only sub-device), with or without the tap's drift compensation, asks for periods of 480 frames
// (or the option period) and starts the aggregate's I/O for three seconds. A stall holds the recorder's 50th callback for
// that many milliseconds, as a late callback of a busy machine would, a player stall the player's 60th; restart=1 stops
// and starts the aggregate's I/O again after a jump of its sample time, to see whether that brings the tap back.
//
// The ramp makes every frame checkable: after the first frame of sound, each frame of the first channel continues the
// ramp of the one before it (a slope the first two frames of sound measure, or a wrap), is silence, or is a break (lost,
// repeated or resampled frames). Per session it reports the first callback and the first sound after the start, the
// silent callbacks after the first sound, the breaks, the jumps of the input's sample time and the longest gap.
//
// Usage: tap-reference <device name part> <sessions> <plain|clock|main> [drift=1|0] [stall=milliseconds]
//        [playerstall=milliseconds] [period=frames] [restart=1|0]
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

/// The frames of one period of the ramp.
let rampFrames: Int64 = 4_800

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
    var previous: Float = 0
    var slope: Float = 0
    var breaks = 0
    var firstBreakAt = -1
    var trailingSilent = 0
    var playerCallbacks = 0
    var jumpPending = false
    var restarts = 0
}

let arguments = CommandLine.arguments
guard arguments.count >= 4 else {
    fail("usage: tap-reference <device name part> <sessions> <plain|clock|main> [drift=1|0] [stall=milliseconds] "
         + "[playerstall=milliseconds] [period=frames] [restart=1|0]")
}
let (output, uid) = device(named: arguments[1])
let sessions = max(1, Int(arguments[2]) ?? 10)
let variant = arguments[3]
var drift = true
var stallMillis = 0
var periodFrames = 480
var playerStallMillis = 0
var restart = false
for option in arguments.dropFirst(4) {
    let parts = option.split(separator: "=", maxSplits: 1).map(String.init)
    if parts.count == 2 && parts[0] == "drift" {
        drift = parts[1] != "0"
    } else if parts.count == 2 && parts[0] == "stall" {
        stallMillis = Int(parts[1]) ?? 0
    } else if parts.count == 2 && parts[0] == "period" {
        periodFrames = Int(parts[1]) ?? 480
    } else if parts.count == 2 && parts[0] == "playerstall" {
        playerStallMillis = Int(parts[1]) ?? 0
    } else if parts.count == 2 && parts[0] == "restart" {
        restart = parts[1] != "0"
    } else {
        fail("unknown option \(option)")
    }
}
let configuration = "\(variant) drift=\(drift ? 1 : 0) stall=\(stallMillis) playerstall=\(playerStallMillis) period=\(periodFrames) restart=\(restart ? 1 : 0)"
var late = 0
var silent = 0
var dropouts = 0
var broken = 0
var noCallback = 0
var jumped = 0
var unrecovered = 0
for index in 1...sessions {
    let session = Session()
    // the player: a HAL client of the device that plays the ramp on every channel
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
                let position = (session.played + Int64(frame)) % rampFrames
                let value = Float(0.1 + 0.4 * Double(position) / Double(rampFrames))
                for channel in 0..<channels {
                    samples[frame * channels + channel] = value
                }
            }
        }
        session.played += Int64(frames)
        session.playerCallbacks += 1
        if playerStallMillis > 0 && session.playerCallbacks == 60 {
            usleep(useconds_t(playerStallMillis * 1_000))
        }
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
    let subTap: [String: Any] = [kAudioSubTapUIDKey: description.uuid.uuidString, kAudioSubTapDriftCompensationKey: drift]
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
    var period = UInt32(periodFrames)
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
        let channels = max(1, Int(buffer.mNumberChannels))
        let frames = Int(buffer.mDataByteSize) / (4 * channels)
        let samples = data.assumingMemoryBound(to: Float.self)
        if inputTime.pointee.mFlags.contains(.sampleTimeValid) {
            let sampleTime = inputTime.pointee.mSampleTime
            if session.nextSampleTime >= 0 && sampleTime != session.nextSampleTime {
                session.jumps += 1
                // the first callbacks of a start may jump by a period
                session.jumpPending = session.callbacks > 2
                if session.firstJumpAt < 0 {
                    session.firstJumpAt = session.callbacks - 1
                    session.firstJumpBy = sampleTime - session.nextSampleTime
                }
            }
            session.nextSampleTime = sampleTime + Double(frames)
        }
        var loud = false
        for frame in 0..<frames {
            let value = samples[frame * channels]
            if abs(value) < 0.001 {
                session.previous = 0
                continue
            }
            loud = true
            if session.previous != 0 {
                let step = value - session.previous
                // the ramp falls back by 4799 steps once a period, at whatever volume
                let fall = -session.slope * Float(rampFrames - 1)
                let wrap = abs(step - fall) < 0.02 * abs(fall)
                if session.slope == 0 {
                    if step > 0 {
                        session.slope = step
                    }
                } else if !wrap && abs(step - session.slope) > 0.02 * session.slope {
                    session.breaks += 1
                    if session.firstBreakAt < 0 {
                        session.firstBreakAt = session.callbacks - 1
                    }
                }
            }
            session.previous = value
        }
        if loud {
            if session.firstSound == 0 {
                session.firstSound = now
            }
            session.trailingSilent = 0
        } else if session.firstSound != 0 {
            session.silentAfterSound += 1
            session.trailingSilent += 1
        }
        if stallMillis > 0 && session.callbacks == 50 {
            usleep(useconds_t(stallMillis * 1_000))
        }
    }, "AudioDeviceCreateIOProcIDWithBlock(recorder)")
    session.started = nanos()
    check(AudioDeviceStart(aggregate, recorder), "AudioDeviceStart(recorder)")
    // three seconds, restarting the aggregate's I/O after a jump of its sample time when asked
    for _ in 0..<300 {
        Thread.sleep(forTimeInterval: 0.01)
        if restart && session.jumpPending {
            AudioDeviceStop(aggregate, recorder)
            session.jumpPending = false
            session.nextSampleTime = -1
            session.previous = 0
            check(AudioDeviceStart(aggregate, recorder), "AudioDeviceStart(recorder) after a jump")
            session.restarts += 1
        }
    }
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
    if session.breaks > 0 {
        broken += 1
        verdict += " BREAK"
    }
    if session.jumps > 0 {
        jumped += 1
    }
    if session.firstSound != 0 && session.trailingSilent >= 20 {
        unrecovered += 1
        verdict += " SILENT AT THE END"
    }
    print(String(format: "reference session %ld (%@): first callback %.1f ms, first sound %.1f ms after the start, %ld callbacks, %ld silent after the first sound, %ld breaks (the first in callback %ld), longest gap %.1f ms, %ld sample time jumps (the first before callback %ld by %.0f frames), %ld restarts, %ld silent callbacks at the end: %@",
                 index, configuration, first, sound, session.callbacks, session.silentAfterSound, session.breaks, session.firstBreakAt,
                 Double(session.longestGap) / 1e6, session.jumps, session.firstJumpAt, session.firstJumpBy, session.restarts, session.trailingSilent, verdict))
    fflush(stdout)
    Thread.sleep(forTimeInterval: 0.3)
}
print("reference \(configuration): \(sessions) sessions, \(late) first sound over 500 ms after the first callback, \(silent) silent for 3 s, \(noCallback) without a callback, \(dropouts) with silent callbacks after the first sound, \(broken) with breaks in the ramp, \(jumped) with sample time jumps, \(unrecovered) silent at the end after sound")
