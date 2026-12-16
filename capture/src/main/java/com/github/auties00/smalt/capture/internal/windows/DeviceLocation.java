package com.github.auties00.smalt.capture.internal.windows;

import com.github.auties00.smalt.capture.CameraPosition;
import com.github.auties00.smalt.capture.internal.Native;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/**
 * Finds where a camera sits, and whether it is there at all, from the device properties of the
 * configuration manager ({@code cfgmgr32.dll}), which no privacy setting hides.
 *
 * <p>The camera's symbolic link is a device interface; its {@code DEVPKEY_Device_InstanceId} names the
 * device node that exposes it. A node outside the computer's own device container
 * ({@code DEVPKEY_Device_InLocalMachineContainer} false) is an external camera. Otherwise the ACPI
 * physical location descriptor ({@code _PLD}, {@code DEVPKEY_Device_PhysicalDeviceLocation}) of the node,
 * or of the nearest ancestor in the same container, names the panel the camera is mounted on: front or
 * back (ACPI 6.5, section 6.1.8, bits 67 to 69 of the buffer). Anything else is unknown.
 */
final class DeviceLocation {
    /**
     * The {@code CR_SUCCESS} result.
     */
    private static final int CR_SUCCESS = 0;

    /**
     * The {@code CR_NO_SUCH_DEVNODE} result.
     */
    private static final int CR_NO_SUCH_DEVNODE = 0x0D;

    /**
     * The {@code CR_NO_SUCH_DEVICE_INTERFACE} result.
     */
    private static final int CR_NO_SUCH_DEVICE_INTERFACE = 0x37;

    /**
     * The {@code CR_BUFFER_SMALL} result.
     */
    private static final int CR_BUFFER_SMALL = 0x1A;

    /**
     * The {@code _PLD} panel of the front of the enclosure.
     */
    static final int PANEL_FRONT = 4;

    /**
     * The {@code _PLD} panel of the back of the enclosure.
     */
    static final int PANEL_BACK = 5;

    /**
     * The largest number of ancestors searched for a physical location.
     */
    private static final int MAX_ANCESTORS = 4;

    /**
     * The largest property buffer read.
     */
    private static final int MAX_PROPERTY = 4096;

    /**
     * Prevents instantiation.
     */
    private DeviceLocation() {
        throw new AssertionError();
    }

    /**
     * Finds where a camera sits.
     *
     * @param symbolicLink the camera's device interface path
     * @return the position, {@link CameraPosition#UNKNOWN} when the properties are missing or the
     * configuration manager is unavailable
     */
    static CameraPosition of(String symbolicLink) {
        var api = Api.INSTANCE;
        if (api == null) {
            return CameraPosition.UNKNOWN;
        }
        try (var arena = Arena.ofConfined()) {
            var instanceId = api.interfaceProperty(arena, symbolicLink, Keys.INSTANCE_ID);
            if (instanceId == null) {
                return CameraPosition.UNKNOWN;
            }
            var node = api.locate(arena, instanceId);
            if (node == 0) {
                return CameraPosition.UNKNOWN;
            }
            var local = api.nodeProperty(arena, node, Keys.IN_LOCAL_MACHINE_CONTAINER);
            if (local != null && local.length >= 1 && local[0] == 0) {
                return CameraPosition.EXTERNAL;
            }
            var container = api.nodeProperty(arena, node, Keys.CONTAINER_ID);
            for (var depth = 0; depth <= MAX_ANCESTORS && node != 0; depth++) {
                var location = api.nodeProperty(arena, node, Keys.PHYSICAL_DEVICE_LOCATION);
                if (location != null) {
                    return position(location);
                }
                node = api.parent(arena, node);
                if (node != 0 && container != null
                        && !Arrays.equals(container, api.nodeProperty(arena, node, Keys.CONTAINER_ID))) {
                    break;
                }
            }
            return CameraPosition.UNKNOWN;
        } catch (RuntimeException failure) {
            return CameraPosition.UNKNOWN;
        }
    }

    /**
     * Returns whether a camera is known to be missing.
     *
     * @param symbolicLink the camera's device interface path
     * @return {@code true} when the configuration manager knows no such interface or the device that
     * exposes it is not present; {@code false} when the device is present or nothing is known
     */
    static boolean missing(String symbolicLink) {
        var api = Api.INSTANCE;
        if (api == null) {
            return false;
        }
        try (var arena = Arena.ofConfined()) {
            var instanceId = api.interfaceProperty(arena, symbolicLink, Keys.INSTANCE_ID);
            return instanceId == null
                    ? api.interfaceResult(arena, symbolicLink, Keys.INSTANCE_ID) == CR_NO_SUCH_DEVICE_INTERFACE
                    : api.locateResult(arena, instanceId, arena.allocate(JAVA_INT)) == CR_NO_SUCH_DEVNODE;
        }
    }

    /**
     * Reads the panel of an ACPI physical location descriptor.
     *
     * @param pld the {@code _PLD} buffer
     * @return {@link CameraPosition#FRONT} or {@link CameraPosition#BACK} for those panels, else
     * {@link CameraPosition#UNKNOWN}
     */
    static CameraPosition position(byte[] pld) {
        if (pld.length < 9) {
            return CameraPosition.UNKNOWN;
        }
        return switch ((pld[8] >> 3) & 0x7) {
            case PANEL_FRONT -> CameraPosition.FRONT;
            case PANEL_BACK -> CameraPosition.BACK;
            default -> CameraPosition.UNKNOWN;
        };
    }

    /**
     * The {@code DEVPROPKEY}s read, each a 16-byte GUID and a 32-bit property identifier.
     */
    private enum Keys {
        /**
         * {@code DEVPKEY_Device_InstanceId}.
         */
        INSTANCE_ID("78C34FC8-104A-4ACA-9EA4-524D52996E57", 256),

        /**
         * {@code DEVPKEY_Device_ContainerId}.
         */
        CONTAINER_ID("8C7ED206-3F8A-4827-B3AB-AE9E1FAEFC6C", 2),

        /**
         * {@code DEVPKEY_Device_InLocalMachineContainer}.
         */
        IN_LOCAL_MACHINE_CONTAINER("8C7ED206-3F8A-4827-B3AB-AE9E1FAEFC6C", 4),

        /**
         * {@code DEVPKEY_Device_PhysicalDeviceLocation}.
         */
        PHYSICAL_DEVICE_LOCATION("540B947E-8B40-45BC-A8A2-6A0B894CBDA2", 9);

        /**
         * The property set.
         */
        private final String guid;

        /**
         * The property identifier within the set.
         */
        private final int pid;

        Keys(String guid, int pid) {
            this.guid = guid;
            this.pid = pid;
        }

        /**
         * Lays out the key.
         *
         * @param arena the arena of the structure
         * @return the {@code DEVPROPKEY}
         */
        MemorySegment allocate(Arena arena) {
            var key = arena.allocate(20, 4);
            MemorySegment.copy(Com.guid(guid), 0, key, 0, 16);
            key.set(JAVA_INT, 16, pid);
            return key;
        }
    }

    /**
     * The configuration manager functions.
     *
     * @param getInterfaceProperty {@code CM_Get_Device_Interface_PropertyW}
     * @param locate {@code CM_Locate_DevNodeW}
     * @param getNodeProperty {@code CM_Get_DevNode_PropertyW}
     * @param getParent {@code CM_Get_Parent}
     */
    private record Api(MethodHandle getInterfaceProperty, MethodHandle locate, MethodHandle getNodeProperty,
                       MethodHandle getParent) {
        /**
         * The bound functions, or {@code null} when {@code cfgmgr32.dll} is unavailable.
         */
        static final Api INSTANCE = bind();

        /**
         * Binds the functions.
         *
         * @return the functions, or {@code null} when the library or a function is missing
         */
        private static Api bind() {
            try {
                var library = Native.library("cfgmgr32").orElse(null);
                if (library == null) {
                    return null;
                }
                var property = FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, JAVA_INT);
                var nodeProperty = FunctionDescriptor.of(JAVA_INT, JAVA_INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS, JAVA_INT);
                return new Api(
                        Native.function(library, "CM_Get_Device_Interface_PropertyW", property),
                        Native.function(library, "CM_Locate_DevNodeW", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT)),
                        Native.function(library, "CM_Get_DevNode_PropertyW", nodeProperty),
                        Native.function(library, "CM_Get_Parent", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT)));
            } catch (RuntimeException | LinkageError failure) {
                return null;
            }
        }

        /**
         * Reads a string property of a device interface.
         *
         * @return the string, or {@code null} when it is missing
         */
        String interfaceProperty(Arena arena, String path, Keys key) {
            var bytes = read(arena, interfaceCall(arena, path, key));
            if (bytes == null || bytes.length < 2) {
                return null;
            }
            var text = new String(bytes, StandardCharsets.UTF_16LE);
            var end = text.indexOf('\0');
            return end < 0 ? text : text.substring(0, end);
        }

        /**
         * Asks for the size of a property of a device interface.
         *
         * @return the {@code CONFIGRET}
         */
        int interfaceResult(Arena arena, String path, Keys key) {
            return result(interfaceCall(arena, path, key), new PropertyBuffer(MemorySegment.NULL, arena.allocate(JAVA_INT)));
        }

        /**
         * Returns the getter of a property of a device interface.
         */
        private PropertyCall interfaceCall(Arena arena, String path, Keys key) {
            return size -> (int) getInterfaceProperty.invokeExact(arena.allocateFrom(path, StandardCharsets.UTF_16LE),
                    key.allocate(arena), arena.allocate(JAVA_INT), size.buffer(), size.length(), 0);
        }

        /**
         * Reads a property of a device node.
         *
         * @return the raw value, or {@code null} when it is missing
         */
        byte[] nodeProperty(Arena arena, int node, Keys key) {
            return read(arena, size -> (int) getNodeProperty.invokeExact(node, key.allocate(arena), arena.allocate(JAVA_INT),
                    size.buffer(), size.length(), 0));
        }

        /**
         * Finds the device node of an instance identifier.
         *
         * @return the node, or {@code 0} when there is none
         */
        int locate(Arena arena, String instanceId) {
            var node = arena.allocate(JAVA_INT);
            return locateResult(arena, instanceId, node) == CR_SUCCESS ? node.get(JAVA_INT, 0) : 0;
        }

        /**
         * Finds the device node of an instance identifier among the devices that are present.
         *
         * @param node the slot receiving the node
         * @return the {@code CONFIGRET}
         */
        int locateResult(Arena arena, String instanceId, MemorySegment node) {
            try {
                return (int) locate.invokeExact(node, arena.allocateFrom(instanceId, StandardCharsets.UTF_16LE), 0);
            } catch (Throwable failure) {
                throw Native.rethrow(failure);
            }
        }

        /**
         * Finds the parent of a device node.
         *
         * @return the parent, or {@code 0} at the root
         */
        int parent(Arena arena, int node) {
            var parent = arena.allocate(JAVA_INT);
            int result;
            try {
                result = (int) getParent.invokeExact(parent, node, 0);
            } catch (Throwable failure) {
                throw Native.rethrow(failure);
            }
            return result == CR_SUCCESS ? parent.get(JAVA_INT, 0) : 0;
        }

        /**
         * Calls a property getter twice: once for the size, once for the value.
         *
         * @param call the getter, given the buffer and its size slot
         * @return the value, or {@code null} when the property is missing or too large
         */
        private static byte[] read(Arena arena, PropertyCall call) {
            var length = arena.allocate(JAVA_INT);
            var result = result(call, new PropertyBuffer(MemorySegment.NULL, length));
            if (result != CR_BUFFER_SMALL && result != CR_SUCCESS) {
                return null;
            }
            var bytes = length.get(JAVA_INT, 0);
            if (bytes <= 0 || bytes > MAX_PROPERTY) {
                return null;
            }
            var buffer = arena.allocate(bytes);
            if (result(call, new PropertyBuffer(buffer, length)) != CR_SUCCESS) {
                return null;
            }
            return buffer.asSlice(0, Math.min(bytes, length.get(JAVA_INT, 0))).toArray(JAVA_BYTE);
        }

        /**
         * Calls a property getter once.
         *
         * @return the {@code CONFIGRET}
         */
        private static int result(PropertyCall call, PropertyBuffer size) {
            try {
                return call.invoke(size);
            } catch (Throwable failure) {
                throw Native.rethrow(failure);
            }
        }
    }

    /**
     * A property value buffer and its size slot.
     *
     * @param buffer the buffer, {@link MemorySegment#NULL} to ask for the size
     * @param length the {@code ULONG} holding the buffer's size in and the property's size out
     */
    private record PropertyBuffer(MemorySegment buffer, MemorySegment length) {
    }

    /**
     * One call of a property getter.
     */
    @FunctionalInterface
    private interface PropertyCall {
        /**
         * Calls the getter.
         *
         * @param size the buffer and its size slot
         * @return the {@code CONFIGRET}
         * @throws Throwable if the downcall throws
         */
        int invoke(PropertyBuffer size) throws Throwable;
    }
}
