// The changes of change-macos.sh that need CoreAudio: the nominal rate of a device, and an aggregate device over
// BlackHole 16ch that comes and goes as a device that is plugged in and out does.
import CoreAudio
import Foundation

func address(_ selector: AudioObjectPropertySelector) -> AudioObjectPropertyAddress {
    AudioObjectPropertyAddress(mSelector: selector, mScope: kAudioObjectPropertyScopeGlobal, mElement: kAudioObjectPropertyElementMain)
}

func text(_ object: AudioObjectID, _ selector: AudioObjectPropertySelector) -> String {
    var property = address(selector)
    var value: Unmanaged<CFString>?
    var size = UInt32(MemoryLayout<Unmanaged<CFString>?>.size)
    guard AudioObjectGetPropertyData(object, &property, 0, nil, &size, &value) == noErr, let found = value else { return "" }
    return found.takeRetainedValue() as String
}

func devices() -> [AudioObjectID] {
    var property = address(kAudioHardwarePropertyDevices)
    var size: UInt32 = 0
    AudioObjectGetPropertyDataSize(AudioObjectID(kAudioObjectSystemObject), &property, 0, nil, &size)
    var list = [AudioObjectID](repeating: 0, count: Int(size) / MemoryLayout<AudioObjectID>.size)
    AudioObjectGetPropertyData(AudioObjectID(kAudioObjectSystemObject), &property, 0, nil, &size, &list)
    return list
}

func check(_ status: OSStatus) {
    if status != noErr { print("failed with \(status)"); exit(1) }
}

let verb = CommandLine.arguments[1], name = CommandLine.arguments[2]
switch verb {
case "enable":
    let base = devices().first { text($0, kAudioObjectPropertyName) == "BlackHole 16ch" }!
    let description: [String: Any] = [
        kAudioAggregateDeviceNameKey: name, kAudioAggregateDeviceUIDKey: "smalt-harness-" + name,
        kAudioAggregateDeviceSubDeviceListKey: [[kAudioSubDeviceUIDKey: text(base, kAudioDevicePropertyDeviceUID)]],
    ]
    var created: AudioObjectID = 0
    check(AudioHardwareCreateAggregateDevice(description as CFDictionary, &created))
case "disable":
    for device in devices() where text(device, kAudioObjectPropertyName) == name { check(AudioHardwareDestroyAggregateDevice(device)) }
case "rate":
    let device = devices().first { text($0, kAudioObjectPropertyName) == name }!
    var property = address(kAudioDevicePropertyNominalSampleRate)
    var rate = Float64(CommandLine.arguments[3])!
    check(AudioObjectSetPropertyData(device, &property, 0, nil, UInt32(MemoryLayout<Float64>.size), &rate))
default:
    exit(1)
}
