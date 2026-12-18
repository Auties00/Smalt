// A process tap recorder written only against Apple's APIs, the reference of the tap soak (.github/workflows/tap-soak.yml):
// whether a tap's stream starts late, goes silent or slips after a jump of its sample time on the runner without Smalt.
// Each session starts a HAL client that plays a ramp on the device (0.1 to 0.5 over 4800 frames, then again, on every
// channel), creates a private tap of the device's first output stream (every process but none, as CoreAudioTap creates
// it) and a private aggregate holding it (plain: the tap alone; clock: the device as the aggregate's clock; main: the
// device as its main and only sub-device), with or without the tap's drift compensation, asks for periods of 480 frames
// (or the option period) and starts the aggregate's I/O for three seconds. A stall holds the recorder's 50th callback for
// that many milliseconds, as a late callback of a busy machine would, a player stall the player's 60th; restart=1 stops
// and starts the aggregate's I/O again after a jump of its sample time, to see whether that brings the tap back;
// latency gives the tap that many frames of extra input latency in the aggregate (kAudioSubTapExtraInputLatencyKey).
//
// The ramp makes every frame checkable: each frame of the first channel is silence, or names its place in the ramp,
// which must follow the place of the last frame of sound by the frames since it (zeros in place of frames keep the
// places, lost, repeated, shifted or resampled frames break them). Per session it reports the first callback and the
// first sound after the start, the silent callbacks and the zero frames after the first sound, the blocks part sound
// and part zeros and whether their zeros end or start them, the breaks, the jumps of the input's sample time and the
// longest gap.
//
// Usage: tap-reference <device name part> <sessions> <plain|clock|main> [drift=1|0] [stall=milliseconds]
//        [playerstall=milliseconds] [period=frames] [restart=1|0] [latency=frames]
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
    var lastPosition: Int64 = -1
    var sinceLoud: Int64 = 1
    var offScale = 0
    var breaks = 0
    var firstBreakAt = -1
    var trailingSilent = 0
    var playerCallbacks = 0
    var jumpPending = false
    var restarts = 0
    var zeroFrames = 0
    var zeroTails = 0
    var zeroHeads = 0
    var partialBlocks = 0
}

let arguments = CommandLine.arguments
guard arguments.count >= 4 else {
    fail("usage: tap-reference <device name part> <sessions> <plain|clock|main> [drift=1|0] [stall=milliseconds] "
         + "[playerstall=milliseconds] [period=frames] [restart=1|0] [latency=frames]")
}
let (output, uid) = device(named: arguments[1])
let sessions = max(1, Int(arguments[2]) ?? 10)
let variant = arguments[3]
var drift = true
var stallMillis = 0
var periodFrames = 480
var playerStallMillis = 0
var restart = false
var latencyFrames = 0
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
    } else if parts.count == 2 && parts[0] == "latency" {
        latencyFrames = Int(parts[1]) ?? 0
    } else {
        fail("unknown option \(option)")
    }
}
let configuration = "\(variant) drift=\(drift ? 1 : 0) stall=\(stallMillis) playerstall=\(playerStallMillis) period=\(periodFrames) restart=\(restart ? 1 : 0) latency=\(latencyFrames)"
var late = 0
var silent = 0
var dropouts = 0
var broken = 0
var noCallback = 0
var jumped = 0
var unrecovered = 0
var partial = 0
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
    var subTap: [String: Any] = [kAudioSubTapUIDKey: description.uuid.uuidString, kAudioSubTapDriftCompensationKey: drift]
    if latencyFrames > 0 {
        // kAudioSubTapExtraInputLatencyKey
        subTap["latency-in"] = latencyFrames
    }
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
        var zeros = 0
        let counting = session.firstSound != 0
        for frame in 0..<frames {
            let value = samples[frame * channels]
            if abs(value) < 0.001 {
                zeros += 1
                session.sinceLoud += 1
                if counting || loud {
                    session.zeroFrames += 1
                }
                continue
            }
            loud = true
            // the frame's place in the ramp, exact while the ramp arrives at full scale
            let position = Int64(((Double(value) - 0.1) / 0.4 * Double(rampFrames)).rounded())
            if position < 0 || position >= rampFrames {
                session.offScale += 1
            } else if session.lastPosition >= 0 && position != (session.lastPosition + session.sinceLoud) % rampFrames {
                session.breaks += 1
                if session.firstBreakAt < 0 {
                    session.firstBreakAt = session.callbacks - 1
                }
            }
            session.lastPosition = position
            session.sinceLoud = 1
        }
        if loud && zeros > 0 && (counting || abs(samples[0]) >= 0.001) {
            session.partialBlocks += 1
            if abs(samples[(frames - 1) * channels]) < 0.001 {
                session.zeroTails += 1
            }
            if abs(samples[0]) < 0.001 {
                session.zeroHeads += 1
            }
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
            session.lastPosition = -1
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
    if session.partialBlocks > 0 {
        partial += 1
        verdict += " PARTIAL"
    }
    if session.offScale > 0 {
        verdict += " OFF SCALE"
    }
    print(String(format: "reference session %ld (%@): first callback %.1f ms, first sound %.1f ms after the start, %ld callbacks, %ld silent after the first sound, %ld zero frames after the first sound in %ld partial blocks (%ld ending, %ld starting with zeros), %ld breaks (the first in callback %ld), %ld frames off the ramp's scale, longest gap %.1f ms, %ld sample time jumps (the first before callback %ld by %.0f frames), %ld restarts, %ld silent callbacks at the end: %@",
                 index, configuration, first, sound, session.callbacks, session.silentAfterSound, session.zeroFrames, session.partialBlocks,
                 session.zeroTails, session.zeroHeads, session.breaks, session.firstBreakAt, session.offScale,
                 Double(session.longestGap) / 1e6, session.jumps, session.firstJumpAt, session.firstJumpBy, session.restarts, session.trailingSilent, verdict))
    fflush(stdout)
    Thread.sleep(forTimeInterval: 0.3)
}
print("reference \(configuration): \(sessions) sessions, \(late) first sound over 500 ms after the first callback, \(silent) silent for 3 s, \(noCallback) without a callback, \(dropouts) with silent callbacks after the first sound, \(broken) with breaks in the ramp, \(jumped) with sample time jumps, \(unrecovered) silent at the end after sound, \(partial) with blocks part sound, part zeros")
