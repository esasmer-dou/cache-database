package com.reactor.cachedb.redis;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class JfrPinningRecorderTest {
    @TempDir
    Path temp;

    @Test
    void recorderSupportsCurrentJdkVendorAndRespectsFailClosedRequirementFlag() throws Exception {
        boolean hasJfrModule = ModuleLayer.boot().findModule("jdk.jfr").isPresent();
        if (!hasJfrModule) {
            assertFalse(JfrPinningRecorder.isAvailable());
            String previous = System.getProperty("cachedb.jfr.required");
            try {
                System.clearProperty("cachedb.jfr.required");
                try (var recorder = JfrPinningRecorder.startZeroThreshold(Duration.ofSeconds(5), 4L * 1024 * 1024)) {
                    assertFalse(recorder.active());
                    var summary = recorder.stopAndInspect(temp.resolve("skipped.jfr"), "0\\s*(ns|us|ms|s)");
                    assertFalse(summary.recorded());
                }
                System.setProperty("cachedb.jfr.required", "true");
                assertThrows(AssertionError.class,
                        () -> JfrPinningRecorder.startZeroThreshold(Duration.ofSeconds(5), 4L * 1024 * 1024));
            } finally {
                if (previous == null) System.clearProperty("cachedb.jfr.required");
                else System.setProperty("cachedb.jfr.required", previous);
            }
            return;
        }
        if (!JfrPinningRecorder.isAvailable()) return;
        Path output = temp.resolve("portable-pinning.jfr");
        try (var recorder = JfrPinningRecorder.startZeroThreshold(Duration.ofSeconds(10), 8L * 1024 * 1024)) {
            assertTrue(recorder.active());
            Thread worker = Thread.ofVirtual().start(() -> assertTrue(Thread.currentThread().isVirtual()));
            worker.join(2000);
            var summary = recorder.stopAndInspect(output, "0\\s*(ns|us|ms|s)");
            assertTrue(summary.recorded());
            assertEquals(0, summary.cachedbPins());
            assertTrue(Files.exists(output));
        }
    }
}
