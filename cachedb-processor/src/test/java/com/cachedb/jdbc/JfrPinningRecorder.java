package com.reactor.cachedb.jdbc;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Map;

final class JfrPinningRecorder implements AutoCloseable {
    private static final boolean AVAILABLE = probeJfr();

    private final Object recording;
    private final long maxSizeBytes;
    private boolean stopped;

    private JfrPinningRecorder(Object recording, long maxSizeBytes) {
        this.recording = recording;
        this.maxSizeBytes = maxSizeBytes;
    }

    static JfrPinningRecorder startFromSettingsWithSocketRead(Path jfcPath, Duration maxDuration, long maxSizeBytes) throws Exception {
        assertTrue(Files.isRegularFile(jfcPath), "Missing JFR configuration file: " + jfcPath);
        if (!AVAILABLE) {
            if (Boolean.getBoolean("cachedb.jfr.required")) {
                fail("jdk.jfr with jdk.VirtualThreadPinned is required when -Dcachedb.jfr.required=true");
            }
            return new JfrPinningRecorder(null, maxSizeBytes);
        }
        Class<?> configClass = Class.forName("jdk.jfr.Configuration");
        Object config = configClass.getMethod("create", Path.class).invoke(null, jfcPath);
        @SuppressWarnings("unchecked")
        var settings = (Map<String, String>) configClass.getMethod("getSettings").invoke(config);
        assertEquals("true", settings.get("jdk.VirtualThreadPinned#enabled"));
        assertEquals("true", settings.get("jdk.VirtualThreadPinned#stackTrace"));
        assertEquals("20 ms", settings.get("jdk.VirtualThreadPinned#threshold"));
        Class<?> recordingClass = Class.forName("jdk.jfr.Recording");
        Object rec = recordingClass.getConstructor(configClass).newInstance(config);
        try {
            Object socketSettings = recordingClass.getMethod("enable", String.class).invoke(rec, "jdk.SocketRead");
            socketSettings = socketSettings.getClass().getMethod("withThreshold", Duration.class)
                    .invoke(socketSettings, Duration.ofMillis(20));
            socketSettings.getClass().getMethod("withStackTrace").invoke(socketSettings);
            recordingClass.getMethod("setMaxSize", long.class).invoke(rec, maxSizeBytes);
            recordingClass.getMethod("setDuration", Duration.class).invoke(rec, maxDuration);
            recordingClass.getMethod("start").invoke(rec);
            return new JfrPinningRecorder(rec, maxSizeBytes);
        } catch (Throwable failure) {
            closeQuietly(rec);
            if (failure instanceof Exception ex) throw ex;
            throw (Error) failure;
        }
    }

    void stopAndDump(Path output) throws Exception {
        if (recording == null) return;
        if (!stopped) {
            recording.getClass().getMethod("stop").invoke(recording);
            stopped = true;
        }
        if (output.getParent() != null) Files.createDirectories(output.getParent());
        recording.getClass().getMethod("dump", Path.class).invoke(recording, output);
        assertTrue(Files.size(output) > 0 && Files.size(output) <= maxSizeBytes);
    }

    Summary inspect(Path output, String socketThreadName, String socketFrameClass) throws Exception {
        if (recording == null) {
            return new Summary(false, 0, 0, 0, 0, 1, true, true);
        }
        int events = 0, pins = 0, cachedbPins = 0, loss = 0, sockets = 0;
        boolean setting = false, enabled = false;
        long pinnedId = findPinnedEventTypeId();
        Class<?> recordingFileClass = Class.forName("jdk.jfr.consumer.RecordingFile");
        try (var reader = (AutoCloseable) recordingFileClass.getConstructor(Path.class).newInstance(output)) {
            var hasMore = recordingFileClass.getMethod("hasMoreEvents");
            var readEvent = recordingFileClass.getMethod("readEvent");
            while ((boolean) hasMore.invoke(reader)) {
                assertTrue(++events <= 10_000);
                Object event = readEvent.invoke(reader);
                Object eventType = event.getClass().getMethod("getEventType").invoke(event);
                String name = (String) eventType.getClass().getMethod("getName").invoke(eventType);
                if ("jdk.DataLoss".equals(name)) loss++;
                if ("jdk.VirtualThreadPinned".equals(name)) {
                    pins++;
                    Object trace = event.getClass().getMethod("getStackTrace").invoke(event);
                    if (trace != null) {
                        @SuppressWarnings("unchecked")
                        var frames = (List<Object>) trace.getClass().getMethod("getFrames").invoke(trace);
                        if (hasFramePrefix(frames, "com.reactor.cachedb")) cachedbPins++;
                    }
                }
                if ("jdk.SocketRead".equals(name)) {
                    Object thread = event.getClass().getMethod("getThread").invoke(event);
                    Duration duration = (Duration) event.getClass().getMethod("getDuration").invoke(event);
                    Object trace = event.getClass().getMethod("getStackTrace").invoke(event);
                    if (thread != null
                            && (boolean) thread.getClass().getMethod("isVirtual").invoke(thread)
                            && socketThreadName.equals(thread.getClass().getMethod("getJavaName").invoke(thread))
                            && duration.compareTo(Duration.ofMillis(20)) >= 0
                            && trace != null) {
                        @SuppressWarnings("unchecked")
                        var frames = (List<Object>) trace.getClass().getMethod("getFrames").invoke(trace);
                        if (hasExactFrameClass(frames, socketFrameClass)) sockets++;
                    }
                }
                if ("jdk.ActiveSetting".equals(name)) {
                    long id = (long) event.getClass().getMethod("getLong", String.class).invoke(event, "id");
                    if (id == pinnedId) {
                        String settingName = (String) event.getClass().getMethod("getString", String.class).invoke(event, "name");
                        String value = (String) event.getClass().getMethod("getString", String.class).invoke(event, "value");
                        if ("threshold".equals(settingName) && "20 ms".equals(value)) setting = true;
                        if ("enabled".equals(settingName) && "true".equals(value)) enabled = true;
                    }
                }
            }
        }
        return new Summary(true, events, pins, cachedbPins, loss, sockets, enabled, setting);
    }

    @Override
    public void close() {
        closeQuietly(recording);
    }

    record Summary(boolean recorded, int events, int pins, int cachedbPins, int dataLoss, int virtualSocketReads,
            boolean enabledObserved, boolean threshold20msObserved) {}

    private static boolean hasFramePrefix(List<Object> frames, String prefix) throws Exception {
        for (Object frame : frames) {
            Object method = frame.getClass().getMethod("getMethod").invoke(frame);
            Object type = method.getClass().getMethod("getType").invoke(method);
            String typeName = (String) type.getClass().getMethod("getName").invoke(type);
            if (typeName != null && typeName.startsWith(prefix)) return true;
        }
        return false;
    }

    private static boolean hasExactFrameClass(List<Object> frames, String expected) throws Exception {
        for (Object frame : frames) {
            Object method = frame.getClass().getMethod("getMethod").invoke(frame);
            Object type = method.getClass().getMethod("getType").invoke(method);
            String typeName = (String) type.getClass().getMethod("getName").invoke(type);
            if (expected.equals(typeName)) return true;
        }
        return false;
    }

    private static long findPinnedEventTypeId() throws Exception {
        Class<?> frClass = Class.forName("jdk.jfr.FlightRecorder");
        Object fr = frClass.getMethod("getFlightRecorder").invoke(null);
        @SuppressWarnings("unchecked")
        var types = (Collection<Object>) frClass.getMethod("getEventTypes").invoke(fr);
        for (Object type : types) {
            String name = (String) type.getClass().getMethod("getName").invoke(type);
            if ("jdk.VirtualThreadPinned".equals(name)) {
                return (long) type.getClass().getMethod("getId").invoke(type);
            }
        }
        throw new IllegalStateException("Missing jdk.VirtualThreadPinned event type");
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
