package com.github.auties00.smalt.capture.internal.windows;

import com.github.auties00.smalt.capture.audio.VoiceProcessingState;
import com.github.auties00.smalt.capture.internal.Native;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/**
 * Tells whether an acoustic echo canceller of the endpoint processes a capture stream of the {@code Communications}
 * category, the stream of a capture with voice processing.
 *
 * <p>Windows 11 lists the effects of the stream itself: the initialized audio client's {@code IAudioEffectsManager}
 * service, whose {@code GetAudioEffects} names each effect and whether it is on. That list holds the effects an
 * audio processing object reports as controllable ({@code IAudioSystemEffects3}), which an older one does not, so an
 * echo canceller it leaves out is looked for in the second list. The WinRT {@code AudioCaptureEffectsManager} lists the
 * effects the endpoint runs on a stream of the {@code Communications} category in the default processing mode, the
 * category and mode of the stream ({@code IAudioSystemEffects2::GetEffectsList}); Windows 10 has only this one. An echo
 * canceller the stream's list names decides, on or off; otherwise one in the endpoint's list is applied. Without
 * either list the state is {@link VoiceProcessingState#UNKNOWN}. The interface identifiers, slots and the effect type
 * are those of the Windows SDK headers {@code audioclient.h}, {@code ksmedia.h} and {@code windows.media.effects.h}.
 *
 * <p>The reader is created, read and closed on the stream thread, in the COM multithreaded apartment.
 */
final class WasapiEffects implements AutoCloseable {
    /**
     * {@code IAudioEffectsManager}, a service of an initialized audio client from Windows 11.
     */
    static final MemorySegment IID_EFFECTS_MANAGER = Com.guid("4460B3AE-4B44-4527-8676-7548A8ACD260");

    /**
     * {@code IAudioEffectsManager::GetAudioEffects}.
     */
    private static final int MANAGER_GET_AUDIO_EFFECTS = 5;

    /**
     * {@code AUDIO_EFFECT_TYPE_ACOUSTIC_ECHO_CANCELLATION}, the identifier of an echo canceller in an
     * {@code AUDIO_EFFECT}.
     */
    static final MemorySegment ECHO_CANCELLATION = Com.guid("6F64ADBE-8211-11E2-8C70-2C27D7F001FA");

    /**
     * The size of an {@code AUDIO_EFFECT}: the {@code GUID id}, {@code BOOL canSetState} and
     * {@code AUDIO_EFFECT_STATE state}.
     */
    static final long EFFECT_SIZE = 24;

    /**
     * The offset of {@code AUDIO_EFFECT.state}.
     */
    static final long EFFECT_STATE = 20;

    /**
     * {@code AUDIO_EFFECT_STATE_ON}.
     */
    static final int STATE_ON = 1;

    /**
     * {@link #streamState()}: an echo canceller that is on.
     */
    static final int ON = 1;

    /**
     * {@link #streamState()}: an echo canceller that is off.
     */
    static final int LISTED_OFF = 0;

    /**
     * {@link #streamState()}: no echo canceller.
     */
    static final int NOT_LISTED = -1;

    /**
     * {@link #streamState()}: the list could not be read.
     */
    static final int UNREAD = -2;

    /**
     * How many polls of a stream whose own list names no echo canceller read the endpoint's list once.
     */
    static final int ENDPOINT_POLLS = 5;

    /**
     * The runtime class whose statics create the effects managers.
     */
    private static final String MANAGER_CLASS = "Windows.Media.Effects.AudioEffectsManager";

    /**
     * {@code IAudioEffectsManagerStatics}.
     */
    private static final MemorySegment IID_MANAGER_STATICS = Com.guid("66406C04-86FA-47CC-A315-F489D8C3FE10");

    /**
     * {@code IAudioEffectsManagerStatics::CreateAudioCaptureEffectsManager}, after the three methods of
     * {@code IUnknown}, the three of {@code IInspectable} and the two that create render managers.
     */
    private static final int STATICS_CREATE_CAPTURE_MANAGER = 8;

    /**
     * {@code IAudioCaptureEffectsManager::GetAudioCaptureEffects}.
     */
    private static final int CAPTURE_MANAGER_GET_EFFECTS = 8;

    /**
     * {@code IVectorView<AudioEffect>::GetAt}.
     */
    private static final int VECTOR_GET_AT = 6;

    /**
     * {@code IVectorView<AudioEffect>::get_Size}.
     */
    private static final int VECTOR_GET_SIZE = 7;

    /**
     * {@code IAudioEffect::get_AudioEffectType}.
     */
    private static final int EFFECT_GET_TYPE = 6;

    /**
     * {@code MediaCategory_Communications}.
     */
    private static final int CATEGORY_COMMUNICATIONS = 1;

    /**
     * {@code AudioEffectType_AcousticEchoCancellation}.
     */
    static final int TYPE_ECHO_CANCELLATION = 1;

    /**
     * The interface of the audio capture devices, which ends the WinRT identifier of an endpoint
     * ({@code DEVINTERFACE_AUDIO_CAPTURE}).
     */
    private static final String CAPTURE_INTERFACE = "{2eef81be-33fa-4800-9670-1cd474972c3f}";

    /**
     * Invokes {@code HRESULT f(this, HSTRING, MediaCategory, IAudioCaptureEffectsManager**)}.
     */
    private static final MethodHandle CREATE_CAPTURE_MANAGER = Native.LINKER.downcallHandle(
            FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT, ADDRESS));

    /**
     * The {@code IAudioEffectsManager} of the stream, or {@link MemorySegment#NULL}.
     */
    private final MemorySegment manager;

    /**
     * The {@code IAudioCaptureEffectsManager} of the endpoint, or {@link MemorySegment#NULL}.
     */
    private final MemorySegment captureManager;

    /**
     * Receives the effects, or the vector of a WinRT list.
     */
    private final MemorySegment slot;

    /**
     * Receives the effect count, or the size of a WinRT list.
     */
    private final MemorySegment count;

    /**
     * The state the endpoint's list last gave, or {@code null} when it is to be read at the next poll.
     */
    private VoiceProcessingState endpoint;

    /**
     * The polls since the endpoint's list was last read beside a readable stream list.
     */
    private int polls;

    /**
     * Receives a WinRT effect.
     */
    private final MemorySegment effect;

    /**
     * Receives the type of a WinRT effect.
     */
    private final MemorySegment type;

    private WasapiEffects(MemorySegment manager, MemorySegment captureManager, Arena arena) {
        this.manager = manager;
        this.captureManager = captureManager;
        this.slot = arena.allocate(ADDRESS);
        this.count = arena.allocate(JAVA_INT);
        this.effect = arena.allocate(ADDRESS);
        this.type = arena.allocate(JAVA_INT);
    }

    /**
     * Opens the reader of a capture stream's effects.
     *
     * @param client the initialized audio client of the stream
     * @param endpointId the endpoint's identifier, from which the WinRT identifier of the device is made
     * @param arena the arena of the stream thread, which holds the reader's buffers
     * @return the reader, which reports {@link VoiceProcessingState#UNKNOWN} when the system lists neither effects
     */
    static WasapiEffects open(MemorySegment client, String endpointId, Arena arena) {
        var service = arena.allocate(ADDRESS);
        var manager = Com.call(client, Wasapi.CLIENT_GET_SERVICE, IID_EFFECTS_MANAGER, service) >= 0 ? service.get(ADDRESS, 0)
                : MemorySegment.NULL;
        return new WasapiEffects(manager, captureManager(endpointId), arena);
    }

    /**
     * Opens the reader of the effects an endpoint runs on its streams of the {@code Communications} category, the
     * WinRT list that stands in for the stream's own where the audio client has none.
     *
     * @param endpointId the endpoint's identifier
     * @param arena the arena of the calling thread, which holds the reader's buffers
     * @return the reader, which reports {@link VoiceProcessingState#UNKNOWN} when the system has no such list
     */
    static WasapiEffects ofEndpoint(String endpointId, Arena arena) {
        return new WasapiEffects(MemorySegment.NULL, captureManager(endpointId), arena);
    }

    /**
     * {@return the lists the reader reads: {@code IAudioEffectsManager}, {@code AudioCaptureEffectsManager}, both
     * joined by {@code +}, or {@code none}}
     */
    String source() {
        var stream = manager.equals(MemorySegment.NULL) ? "" : "IAudioEffectsManager";
        var endpoint = captureManager.equals(MemorySegment.NULL) ? "" : "AudioCaptureEffectsManager";
        return stream.isEmpty() && endpoint.isEmpty() ? "none" : stream.isEmpty() || endpoint.isEmpty() ? stream + endpoint
                : stream + "+" + endpoint;
    }

    /**
     * Returns the WinRT identifier of an endpoint: its device interface path, made of the endpoint's identifier and
     * the interface of the audio capture devices.
     *
     * @param endpointId the endpoint's identifier, such as {@code {0.0.1.00000000}.{guid}}
     * @return the identifier the {@code Windows.Media.Devices} classes take
     */
    static String deviceId(String endpointId) {
        return "\\\\?\\SWD#MMDEVAPI#" + endpointId + "#" + CAPTURE_INTERFACE;
    }

    /**
     * Creates the WinRT effects manager of an endpoint's streams of the {@code Communications} category.
     *
     * @param endpointId the endpoint's identifier
     * @return the {@code IAudioCaptureEffectsManager}, or {@link MemorySegment#NULL} when the system has none
     */
    private static MemorySegment captureManager(String endpointId) {
        if (!GraphicsCapture.linked()) {
            return MemorySegment.NULL;
        }
        try (var arena = Arena.ofConfined()) {
            var slot = arena.allocate(ADDRESS);
            if (GraphicsCapture.factory(MANAGER_CLASS, IID_MANAGER_STATICS, slot) < 0) {
                return MemorySegment.NULL;
            }
            var statics = slot.get(ADDRESS, 0);
            try {
                slot.set(ADDRESS, 0, MemorySegment.NULL);
                var method = Com.method(statics, STATICS_CREATE_CAPTURE_MANAGER);
                var result = GraphicsCapture.withString(deviceId(endpointId),
                        id -> (int) CREATE_CAPTURE_MANAGER.invokeExact(method, statics, id, CATEGORY_COMMUNICATIONS, slot));
                return result < 0 ? MemorySegment.NULL : slot.get(ADDRESS, 0);
            } finally {
                Com.release(statics);
            }
        }
    }

    /**
     * Returns whether an acoustic echo canceller of the endpoint processes the stream now.
     *
     * @return {@link VoiceProcessingState#APPLIED} while the stream's list holds an echo canceller that is on, or holds
     * none and the endpoint's list holds one; {@link VoiceProcessingState#NOT_APPLIED} while the stream's list holds
     * one that is off, or neither list holds one; {@link VoiceProcessingState#UNKNOWN} when no list can be read
     */
    VoiceProcessingState state() {
        var stream = manager.equals(MemorySegment.NULL) ? UNREAD : streamState();
        if (stream == ON || stream == LISTED_OFF) {
            endpoint = null;
            return combine(stream, null);
        }
        // the endpoint's list asks the audio service: beside a readable stream list it is read every few polls
        if (stream == NOT_LISTED && endpoint != null && ++polls < ENDPOINT_POLLS) {
            return combine(stream, endpoint);
        }
        polls = 0;
        var read = captureManager.equals(MemorySegment.NULL) ? VoiceProcessingState.UNKNOWN : endpointState();
        if (read != VoiceProcessingState.UNKNOWN || endpoint == null) {
            // a read that fails keeps what the last one found
            endpoint = read;
        }
        return combine(stream, endpoint);
    }

    /**
     * Combines what the two lists say.
     *
     * @param stream what the stream's list says: {@link #ON}, {@link #LISTED_OFF}, {@link #NOT_LISTED} or
     * {@link #UNREAD}
     * @param endpoint what the endpoint's list says, or {@code null} when the stream's list decides
     * @return {@link VoiceProcessingState#APPLIED} for an echo canceller on in the stream's list, or absent there and
     * listed by the endpoint; {@link VoiceProcessingState#NOT_APPLIED} for one off in the stream's list, or listed by
     * neither; {@link VoiceProcessingState#UNKNOWN} when neither list can be read
     */
    static VoiceProcessingState combine(int stream, VoiceProcessingState endpoint) {
        if (stream == ON) {
            return VoiceProcessingState.APPLIED;
        }
        if (stream == LISTED_OFF) {
            return VoiceProcessingState.NOT_APPLIED;
        }
        if (endpoint == null || endpoint == VoiceProcessingState.UNKNOWN) {
            return stream == NOT_LISTED ? VoiceProcessingState.NOT_APPLIED : VoiceProcessingState.UNKNOWN;
        }
        return endpoint;
    }

    /**
     * Reads the effects of the stream ({@code IAudioEffectsManager::GetAudioEffects}).
     *
     * @return {@link #ON}, {@link #LISTED_OFF}, {@link #NOT_LISTED} or {@link #UNREAD}
     */
    private int streamState() {
        slot.set(ADDRESS, 0, MemorySegment.NULL);
        count.set(JAVA_INT, 0, 0);
        if (Com.call(manager, MANAGER_GET_AUDIO_EFFECTS, slot, count) < 0) {
            return UNREAD;
        }
        var effects = slot.get(ADDRESS, 0);
        try {
            return echoCanceller(effects, count.get(JAVA_INT, 0));
        } finally {
            Com.free(effects);
        }
    }

    /**
     * Finds the echo canceller in an array of {@code AUDIO_EFFECT}s.
     *
     * @param effects the array, or {@link MemorySegment#NULL} when it is empty
     * @param count the number of effects
     * @return {@link #ON} when one {@link #ECHO_CANCELLATION} is in the {@link #STATE_ON} state, {@link #LISTED_OFF}
     * when the array holds it in no other state, {@link #NOT_LISTED} when it does not hold it
     */
    static int echoCanceller(MemorySegment effects, int count) {
        if (effects.equals(MemorySegment.NULL) || count <= 0) {
            return NOT_LISTED;
        }
        var array = effects.reinterpret(EFFECT_SIZE * count);
        var found = NOT_LISTED;
        for (var index = 0; index < count; index++) {
            var entry = array.asSlice(EFFECT_SIZE * index, EFFECT_SIZE);
            if (Com.sameGuid(entry, ECHO_CANCELLATION)) {
                if (entry.get(JAVA_INT, EFFECT_STATE) == STATE_ON) {
                    return ON;
                }
                found = LISTED_OFF;
            }
        }
        return found;
    }

    /**
     * Reads the effects of the endpoint's {@code Communications} streams
     * ({@code IAudioCaptureEffectsManager::GetAudioCaptureEffects}).
     */
    private VoiceProcessingState endpointState() {
        slot.set(ADDRESS, 0, MemorySegment.NULL);
        if (Com.call(captureManager, CAPTURE_MANAGER_GET_EFFECTS, slot) < 0) {
            return VoiceProcessingState.UNKNOWN;
        }
        var vector = slot.get(ADDRESS, 0);
        try {
            if (Com.call(vector, VECTOR_GET_SIZE, count) < 0) {
                return VoiceProcessingState.UNKNOWN;
            }
            var size = count.get(JAVA_INT, 0);
            for (var index = 0; index < size; index++) {
                effect.set(ADDRESS, 0, MemorySegment.NULL);
                if (Com.call(vector, VECTOR_GET_AT, index, effect) < 0) {
                    return VoiceProcessingState.UNKNOWN;
                }
                var item = effect.get(ADDRESS, 0);
                try {
                    if (Com.call(item, EFFECT_GET_TYPE, type) < 0) {
                        return VoiceProcessingState.UNKNOWN;
                    }
                } finally {
                    Com.release(item);
                }
                if (type.get(JAVA_INT, 0) == TYPE_ECHO_CANCELLATION) {
                    return VoiceProcessingState.APPLIED;
                }
            }
            return VoiceProcessingState.NOT_APPLIED;
        } finally {
            Com.release(vector);
        }
    }

    @Override
    public void close() {
        Com.release(manager);
        Com.release(captureManager);
    }
}
