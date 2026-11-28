package com.reactor.cachedb.spring.boot.cache;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Collection;
import java.util.List;

final class JfrPinningRecorder implements AutoCloseable {
    private static final boolean AVAILABLE = probeJfr();

    private final Object recording;
    private final long maxSizeBytes;
    private boolean stopped;

    private JfrPinningRecorder(Object recording, long maxSizeBytes) {
        this.recording = recording;
        this.maxSizeBytes = maxSizeBytes;
    }

    static JfrPinningRecorder startThreshold(Duration threshold, long maxSizeBytes) throws Exception {
        if (!AVAILABLE) {
            if (Boolean.getBoolean("cachedb.jfr.required")) {
                fail("jdk.jfr with jdk.VirtualThreadPinned is required when -Dcachedb.jfr.required=true");
            }
            return new JfrPinningRecorder(null, maxSizeBytes);
        }
        Class<?> recordingClass = Class.forName("jdk.jfr.Recording");
        Object rec = recordingClass.getConstructor().newInstance();
        try {
            recordingClass.getMethod("setMaxSize", long.class).invoke(rec, maxSizeBytes);
            Object settings = recordingClass.getMethod("enable", String.class).invoke(rec, "jdk.VirtualThreadPinned");
            settings = settings.getClass().getMethod("withThreshold", Duration.class).invoke(settings, threshold);
            settings.getClass().getMethod("withStackTrace").invoke(settings);
            recordingClass.getMethod("start").invoke(rec);
            return new JfrPinningRecorder(rec, maxSizeBytes);
        } catch (Throwable failure) {
            closeQuietly(rec);
            if (failure instanceof Exception ex) throw ex;
            throw (Error) failure;
        }
    }

    void stopAndAssertNoCachedbPins(Path output) throws Exception {
        if (recording == null) return;
        if (!stopped) {
            recording.getClass().getMethod("stop").invoke(recording);
            stopped = true;
        }
        recording.getClass().getMethod("dump", Path.class).invoke(recording, output);
        assertTrue(Files.size(output) <= maxSizeBytes);
        int events = 0;
        Class<?> recordingFileClass = Class.forName("jdk.jfr.consumer.RecordingFile");
        try (var reader = (AutoCloseable) recordingFileClass.getConstructor(Path.class).newInstance(output)) {
            var hasMore = recordingFileClass.getMethod("hasMoreEvents");
            var readEvent = recordingFileClass.getMethod("readEvent");
            while ((boolean) hasMore.invoke(reader)) {
                assertTrue(++events <= 10_000, "JFR fixture event budget exceeded");
                Object event = readEvent.invoke(reader);
                Object eventType = event.getClass().getMethod("getEventType").invoke(event);
                String name = (String) eventType.getClass().getMethod("getName").invoke(eventType);
                if (!"jdk.VirtualThreadPinned".equals(name)) continue;
                Object trace = event.getClass().getMethod("getStackTrace").invoke(event);
                if (trace == null) continue;
                @SuppressWarnings("unchecked")
                var frames = (List<Object>) trace.getClass().getMethod("getFrames").invoke(trace);
                for (Object frame : frames) {
                    Object method = frame.getClass().getMethod("getMethod").invoke(frame);
                    Object type = method.getClass().getMethod("getType").invoke(method);
                    String typeName = (String) type.getClass().getMethod("getName").invoke(type);
                    assertFalse(typeName != null && typeName.startsWith("com.reactor.cachedb"),
                            () -> "Pinned CacheDB stack: " + event);
                }
            }
        }
    }

    @Override
    public void close() {
        closeQuietly(recording);
    }

    private static boolean probeJfr() {
        if (ModuleLayer.boot().findModule("jdk.jfr").isEmpty()) return false;
        try {
            Class<?> frClass = Class.forName("jdk.jfr.FlightRecorder");
            if (!(boolean) frClass.getMethod("isAvailable").invoke(null)) return false;
            Object fr = frClass.getMethod("getFlightRecorder").invoke(null);
            @SuppressWarnings("unchecked")
            var types = (Collection<Object>) frClass.getMethod("getEventTypes").invoke(fr);
            for (Object type : types) {
                String name = (String) type.getClass().getMethod("getName").invoke(type);
                if ("jdk.VirtualThreadPinned".equals(name)) return true;
            }
            return false;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void closeQuietly(Object rec) {
        if (rec instanceof AutoCloseable closeable) {
            try { closeable.close(); } catch (Exception ignored) {}
        }
    }
}
