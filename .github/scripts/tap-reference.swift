// A process tap recorder written only against Apple's APIs, the reference of the tap soak (.github/workflows/tap-soak.yml):
// whether a tap's stream starts late, goes silent or slips on the runner without Smalt, and what brings it back. Each
// session starts a HAL client that plays a ramp on the device (0.1 to 0.5 over 4800 frames, then again, on every
// channel), creates a private tap of the device's first output stream (every process but none, as CoreAudioTap creates
// it) and a private aggregate holding it (plain: the tap alone; clock: the device as the aggregate's clock; main: the
// device as its main and only sub-device), with or without the tap's drift compensation and an extra input latency,
// asks for periods of 480 frames (or the option period) and records for three seconds (or the option seconds) of wall
// time. A stall holds the recorder's 50th callback for that many milliseconds, as a late callback of a busy machine
// would, a player stall the player's 60th. restart=io stops and starts the aggregate's I/O, restart=rebuild destroys
// and creates the tap and the aggregate again, after a jump of the aggregate's sample time or after three blocks in a
// row that end in zeros after sound.
//
// The ramp makes every frame checkable: each frame of the first channel is silence, or names its place in the ramp,
// which must follow the place of the last frame of sound by the frames since it (zeros in place of frames keep the
// places, lost, repeated, shifted or resampled frames break them). Per session it reports the first callback and the
// first sound after the start, the silent callbacks and the zero frames after the first sound, the blocks part sound
// and part zeros and whether their zeros end or start them, the breaks, the jumps of the input's sample time, the
// longest gap, the restarts and the zero frames and silent callbacks since the last of them. The player checks the
// device's own loopback input the same way (BlackHole returns what it plays), which tells zeros in what is played
// from zeros the tap adds; the device's latencies and safety offsets head the output. playerrecover=1 stops and starts
// the player's I/O after a jump of its output's sample time, to see whether what is played comes back.
//
// Usage: tap-reference <device name part> <sessions> <plain|clock|main> [aggregate=plain|clock|main] [drift=1|0]
//        [stall=milliseconds] [playerstall=milliseconds] [period=frames] [latency=frames] [restart=none|io|rebuild]
//        [seconds=seconds] [playerrecover=1|0]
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

/// What the I/O blocks of one session saw, written on the I/O threads; the main thread reads it, and clears the
/// restart flags.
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
    var playerStartedCallbacks = 0
    var playerNext: Double = -1
    var playerJumps = 0
    var playerRestartPending = false
    var playerRestarts = 0
    var zeroFrames = 0
    var zeroTails = 0
    var zeroHeads = 0
    var partialBlocks = 0
    // the callbacks of the current recorder, whose first ones may jump by a period at its start
    var recorderCallbacks = 0
    var tailRun = 0
    var restartPending = false
    var restarts = 0
    var restartsAfterJump = 0
    var restartsAfterTails = 0
    var zeroFramesSinceRestart = 0
    var silentSinceRestart = 0
}

/// What the device's own loopback input (BlackHole returns what it plays) showed the player: whether what is
/// played has the zeros the tap delivers. Written on the player's I/O thread.
final class Loopback: @unchecked Sendable {
    var sound = false
    var lastPosition: Int64 = -1
    var sinceLoud: Int64 = 1
    var zeroFrames = 0
    var zeroFramesSinceRestart = 0
    var partialBlocks = 0
    var zeroTails = 0
    var silentBlocks = 0
    var breaks = 0

    func check(_ samples: UnsafeMutablePointer<Float>, _ frames: Int, _ channels: Int) {
        var loud = false
        var zeros = 0
        let counting = sound
        for frame in 0..<frames {
            let value = samples[frame * channels]
            if abs(value) < 0.001 {
                zeros += 1
                sinceLoud += 1
                if counting || loud {
                    zeroFrames += 1
                    zeroFramesSinceRestart += 1
                }
                continue
            }
            loud = true
            let position = Int64(((Double(value) - 0.1) / 0.4 * Double(rampFrames)).rounded())
            if position >= 0 && position < rampFrames && lastPosition >= 0
                && position != (lastPosition + sinceLoud) % rampFrames {
                breaks += 1
            }
            lastPosition = position
            sinceLoud = 1
        }
        if frames > 0 && loud && zeros > 0 && (counting || abs(samples[0]) >= 0.001) {
            partialBlocks += 1
            if abs(samples[(frames - 1) * channels]) < 0.001 {
                zeroTails += 1
            }
        } else if !loud && counting {
            silentBlocks += 1
        }
        if loud {
            sound = true
        }
    }
}

/// Returns a property of a device in a scope as an integer, or -1.
func intProperty(_ object: AudioObjectID, _ selector: AudioObjectPropertySelector, _ scope: AudioObjectPropertyScope) -> Int {
    var where_ = address(selector, scope)
    var value = UInt32(0)
    var size = UInt32(MemoryLayout<UInt32>.size)
    return AudioObjectGetPropertyData(object, &where_, 0, nil, &size, &value) == noErr ? Int(value) : -1
}

/// The tap, the aggregate and the I/O callback of one recorder.
final class Recorder {
    var tap = AudioObjectID(kAudioObjectUnknown)
    var aggregate = AudioObjectID(kAudioObjectUnknown)
    var proc: AudioDeviceIOProcID?
}

let arguments = CommandLine.arguments
guard arguments.count >= 4 else {
    fail("usage: tap-reference <device name part> <sessions> <plain|clock|main> [aggregate=plain|clock|main] [drift=1|0] "
         + "[stall=milliseconds] [playerstall=milliseconds] [period=frames] [latency=frames] [restart=none|io|rebuild] "
         + "[seconds=seconds]")
}
let (output, uid) = device(named: arguments[1])
let sessions = max(1, Int(arguments[2]) ?? 10)
var variant = arguments[3]
var drift = true
var stallMillis = 0
var periodFrames = 480
var playerStallMillis = 0
var restart = "none"
var latencyFrames = 0
var seconds = 3.0
var playerRecover = false
for option in arguments.dropFirst(4) {
    let parts = option.split(separator: "=", maxSplits: 1).map(String.init)
    guard parts.count == 2 else {
        fail("unknown option \(option)")
    }
    switch parts[0] {
    case "aggregate": variant = parts[1]
    case "drift": drift = parts[1] != "0"
    case "stall": stallMillis = Int(parts[1]) ?? 0
    case "period": periodFrames = Int(parts[1]) ?? 480
    case "playerstall": playerStallMillis = Int(parts[1]) ?? 0
    case "restart": restart = parts[1] == "1" ? "io" : (parts[1] == "0" ? "none" : parts[1])
    case "latency": latencyFrames = Int(parts[1]) ?? 0
    case "seconds": seconds = Double(parts[1]) ?? 3
    case "playerrecover": playerRecover = parts[1] != "0"
    default: fail("unknown option \(option)")
    }
}
let configuration = "\(variant) drift=\(drift ? 1 : 0) stall=\(stallMillis) playerstall=\(playerStallMillis) "
    + "period=\(periodFrames) latency=\(latencyFrames) restart=\(restart) seconds=\(seconds) playerrecover=\(playerRecover ? 1 : 0)"

/// The recorder's I/O block: checks every frame of the tap's buffer against the ramp.
func recorderBlock(_ session: Session) -> AudioDeviceIOBlock {
    return { _, inputData, inputTime, _, _ in
        let now = nanos()
        if session.firstCallback == 0 {
            session.firstCallback = now
        } else if now - session.lastCallback > session.longestGap {
            session.longestGap = now - session.lastCallback
        }
        session.lastCallback = now
        session.callbacks += 1
        session.recorderCallbacks += 1
        // the tap's buffer is the last one, after those of a sub-device
        guard let buffer = UnsafeMutableAudioBufferListPointer(UnsafeMutablePointer(mutating: inputData)).last,
              let data = buffer.mData else { return }
        let channels = max(1, Int(buffer.mNumberChannels))
        let frames = Int(buffer.mDataByteSize) / (4 * channels)
        let samples = data.assumingMemoryBound(to: Float.self)
        if inputTime.pointee.mFlags.contains(.sampleTimeValid) {
            let sampleTime = inputTime.pointee.mSampleTime
            if session.nextSampleTime >= 0 && sampleTime != session.nextSampleTime && session.recorderCallbacks > 2 {
                session.jumps += 1
                if !session.restartPending {
                    session.restartPending = true
                    session.restartsAfterJump += 1
                }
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
                    session.zeroFramesSinceRestart += 1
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
        if frames > 0 && loud && zeros > 0 && (counting || abs(samples[0]) >= 0.001) {
            session.partialBlocks += 1
            if abs(samples[(frames - 1) * channels]) < 0.001 {
                session.zeroTails += 1
                session.tailRun += 1
                if session.tailRun >= 3 && !session.restartPending {
                    session.restartPending = true
                    session.restartsAfterTails += 1
                }
            } else {
                session.tailRun = 0
            }
            if abs(samples[0]) < 0.001 {
                session.zeroHeads += 1
            }
        } else {
            session.tailRun = 0
        }
        if loud {
            if session.firstSound == 0 {
                session.firstSound = now
            }
            session.trailingSilent = 0
        } else if session.firstSound != 0 {
            session.silentAfterSound += 1
            session.silentSinceRestart += 1
            session.trailingSilent += 1
        }
        if stallMillis > 0 && session.callbacks == 50 {
            usleep(useconds_t(stallMillis * 1_000))
        }
    }
}

/// Creates the tap and the aggregate of a recorder and starts its I/O.
func startRecorder(_ recorder: Recorder, _ session: Session, _ index: Int) {
    let description = CATapDescription()
    description.name = "tap-reference-\(index)"
    description.processes = []
    description.isExclusive = true
    description.isPrivate = true
    description.deviceUID = uid
    description.stream = 0
    check(AudioHardwareCreateProcessTap(description, &recorder.tap), "AudioHardwareCreateProcessTap")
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
    check(AudioHardwareCreateAggregateDevice(aggregateDescription as CFDictionary, &recorder.aggregate),
          "AudioHardwareCreateAggregateDevice")
    var period = UInt32(periodFrames)
    var periodAddress = address(kAudioDevicePropertyBufferFrameSize)
    _ = AudioObjectSetPropertyData(recorder.aggregate, &periodAddress, 0, nil, UInt32(MemoryLayout<UInt32>.size), &period)
    check(AudioDeviceCreateIOProcIDWithBlock(&recorder.proc, recorder.aggregate, nil, recorderBlock(session)),
          "AudioDeviceCreateIOProcIDWithBlock(recorder)")
    check(AudioDeviceStart(recorder.aggregate, recorder.proc), "AudioDeviceStart(recorder)")
}

/// Stops a recorder's I/O and destroys its aggregate and tap.
func stopRecorder(_ recorder: Recorder) {
    AudioDeviceStop(recorder.aggregate, recorder.proc)
    if let proc = recorder.proc {
        AudioDeviceDestroyIOProcID(recorder.aggregate, proc)
    }
    AudioHardwareDestroyAggregateDevice(recorder.aggregate)
    AudioHardwareDestroyProcessTap(recorder.tap)
    recorder.proc = nil
}

print("device \(arguments[1]): output latency \(intProperty(output, kAudioDevicePropertyLatency, kAudioObjectPropertyScopeOutput)), "
      + "output safety offset \(intProperty(output, kAudioDevicePropertySafetyOffset, kAudioObjectPropertyScopeOutput)), "
      + "input latency \(intProperty(output, kAudioDevicePropertyLatency, kAudioObjectPropertyScopeInput)), "
      + "input safety offset \(intProperty(output, kAudioDevicePropertySafetyOffset, kAudioObjectPropertyScopeInput)), "
      + "buffer frame size \(intProperty(output, kAudioDevicePropertyBufferFrameSize, kAudioObjectPropertyScopeGlobal))")
var late = 0
var silent = 0
var dropouts = 0
var loopbackBroken = 0
var loopbackStill = 0
var broken = 0
var noCallback = 0
var jumped = 0
var unrecovered = 0
var partial = 0
var stillZero = 0
for index in 1...sessions {
    let session = Session()
    let loopback = Loopback()
    // the player: a HAL client of the device that plays the ramp on every channel, and checks the device's loopback
    var player: AudioDeviceIOProcID?
    check(AudioDeviceCreateIOProcIDWithBlock(&player, output, nil) { _, inputData, _, outputData, outputTime in
        session.playerStartedCallbacks += 1
        if outputTime.pointee.mFlags.contains(.sampleTimeValid) {
            let sampleTime = outputTime.pointee.mSampleTime
            if session.playerNext >= 0 && sampleTime != session.playerNext && session.playerStartedCallbacks > 2 {
                session.playerJumps += 1
                session.playerRestartPending = true
            }
            session.playerNext = sampleTime + Double(UnsafeMutableAudioBufferListPointer(outputData).first.map {
                Int($0.mDataByteSize) / (4 * max(1, Int($0.mNumberChannels)))
            } ?? 0)
        }
        if let input = UnsafeMutableAudioBufferListPointer(UnsafeMutablePointer(mutating: inputData)).first,
           let data = input.mData, session.started != 0 {
            let channels = max(1, Int(input.mNumberChannels))
            loopback.check(data.assumingMemoryBound(to: Float.self), Int(input.mDataByteSize) / (4 * channels), channels)
        }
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
    let recorder = Recorder()
    session.started = nanos()
    startRecorder(recorder, session, index)
    // the session's wall time, restarting the recorder when asked and needed
    let end = session.started + UInt64(seconds * 1e9)
    // the loopback returns the gap of a player's restart a little later; its count since the restart starts after it
    var loopbackResetAt: UInt64 = 0
    while nanos() < end {
        usleep(5_000)
        if loopbackResetAt != 0 && nanos() > loopbackResetAt {
            loopback.zeroFramesSinceRestart = 0
            loopbackResetAt = 0
        }
        if session.playerRestartPending {
            session.playerRestartPending = false
            if playerRecover {
                // the player starts again from its device's present
                AudioDeviceStop(output, player)
                session.playerNext = -1
                session.playerStartedCallbacks = 0
                loopback.zeroFramesSinceRestart = 0
                session.playerRestarts += 1
                check(AudioDeviceStart(output, player), "AudioDeviceStart(player) again")
                loopbackResetAt = nanos() + 150_000_000
            }
        }
        if session.restartPending && restart != "none" {
            if restart == "rebuild" {
                stopRecorder(recorder)
            } else {
                AudioDeviceStop(recorder.aggregate, recorder.proc)
            }
            session.nextSampleTime = -1
            session.lastPosition = -1
            session.recorderCallbacks = 0
            session.tailRun = 0
            session.zeroFramesSinceRestart = 0
            session.silentSinceRestart = 0
            session.restarts += 1
            if restart == "rebuild" {
                startRecorder(recorder, session, index)
            } else {
                check(AudioDeviceStart(recorder.aggregate, recorder.proc), "AudioDeviceStart(recorder) again")
            }
            session.restartPending = false
        } else if restart == "none" {
            session.restartPending = false
        }
    }
    stopRecorder(recorder)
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
    if session.zeroFramesSinceRestart > 0 {
        stillZero += 1
        verdict += " ZEROS AFTER THE LAST RESTART"
    }
    if session.offScale > 0 {
        verdict += " OFF SCALE"
    }
    if loopback.zeroFrames > 0 || loopback.breaks > 0 {
        loopbackBroken += 1
        verdict += " LOOPBACK BROKEN"
    }
    if playerRecover && loopback.zeroFramesSinceRestart > 0 {
        loopbackStill += 1
    }
    print(String(format: "loopback of session %ld: %ld zero frames after sound in %ld partial blocks (%ld ending with zeros), "
                 + "%ld silent blocks after sound, %ld breaks; player sample time jumps %ld, player restarts %ld, %ld zero "
                 + "frames since the last", index, loopback.zeroFrames, loopback.partialBlocks, loopback.zeroTails,
                 loopback.silentBlocks, loopback.breaks, session.playerJumps, session.playerRestarts,
                 loopback.zeroFramesSinceRestart))
    print(String(format: "reference session %ld (%@): first callback %.1f ms, first sound %.1f ms after the start, %ld callbacks, "
                 + "%ld silent after the first sound, %ld zero frames after the first sound in %ld partial blocks (%ld ending, "
                 + "%ld starting with zeros), %ld breaks (the first in callback %ld), %ld frames off the ramp's scale, longest "
                 + "gap %.1f ms, %ld sample time jumps (the first before callback %ld by %.0f frames), %ld restarts (%ld after "
                 + "a jump, %ld after zero tails), %ld zero frames and %ld silent callbacks since the last, %ld silent callbacks "
                 + "at the end: %@",
                 index, configuration, first, sound, session.callbacks, session.silentAfterSound, session.zeroFrames,
                 session.partialBlocks, session.zeroTails, session.zeroHeads, session.breaks, session.firstBreakAt,
                 session.offScale, Double(session.longestGap) / 1e6, session.jumps, session.firstJumpAt, session.firstJumpBy,
                 session.restarts, session.restartsAfterJump, session.restartsAfterTails, session.zeroFramesSinceRestart,
                 session.silentSinceRestart, session.trailingSilent, verdict))
    fflush(stdout)
    usleep(300_000)
}
print("reference \(configuration): \(sessions) sessions, \(late) first sound over 500 ms after the first callback, "
      + "\(silent) silent throughout, \(noCallback) without a callback, \(dropouts) with silent callbacks after the first "
      + "sound, \(broken) with breaks in the ramp, \(jumped) with sample time jumps, \(unrecovered) silent at the end after "
      + "sound, \(partial) with blocks part sound, part zeros, \(stillZero) with zero frames after the last restart (or "
      + "throughout without restarts), \(loopbackBroken) whose device loopback had zeros or breaks after sound, \(loopbackStill) whose loopback had zeros after "
      + "the player's last restart")
