import java.lang.instrument.Instrumentation;
import java.nio.file.Files;
import java.nio.file.Path;

/** Writes, when a JVM ends, how wide the vectors were that Smalt used in it: a probe beside the run would only prove the probe. */
public class WidthAgent {
    public static void premain(String folder, Instrumentation instrumentation) {
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            for (var loaded : instrumentation.getAllLoadedClasses()) {
                if (loaded.getName().equals("com.github.auties00.smalt.internal.simd.Simd")) {
                    try {
                        var bits = loaded.getMethod("preferredBits").invoke(null);
                        Files.writeString(Path.of(folder, ProcessHandle.current().pid() + ".txt"), bits + " " + System.getProperty("sun.java.command", "?"));
                    } catch (Throwable failure) {
                        System.err.println("WidthAgent: " + failure);
                    }
                    return;
                }
            }
        }));
    }
}
