package com.reactor.cachedb.starter;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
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

    static boolean isAvailable() {
        return AVAILABLE;
    }

    static JfrPinningRecorder startZeroThreshold(Duration maxDuration, long maxSizeBytes) throws Exception {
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
            recordingClass.getMethod("setDuration", Duration.class).invoke(rec, maxDuration);
            enablePinning(recordingClass, rec, Duration.ZERO);
            recordingClass.getMethod("enable", String.class).invoke(rec, "jdk.ActiveSetting");
            recordingClass.getMethod("enable", String.class).invoke(rec, "jdk.DataLoss");
            recordingClass.getMethod("start").invoke(rec);
            var recorder = new JfrPinningRecorder(rec, maxSizeBytes);
            recorder.assertRunningSettings("0\\s*(ns|us|ms|s)");
            return recorder;
        } catch (Throwable failure) {
            closeQuietly(rec);
            if (failure instanceof Exception ex) throw ex;
            throw (Error) failure;
        }
    }

    static JfrPinningRecorder startFromSettings(Path jfcPath, Duration maxDuration, long maxSizeBytes) throws Exception {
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

    boolean active() {
        return recording != null;
    }

    void assertRunningSettings(String thresholdRegex) throws Exception {
        if (recording == null) return;
        Object state = recording.getClass().getMethod("getState").invoke(recording);
        assertEquals("RUNNING", ((Enum<?>) state).name(), "Workload outlived its JFR window");
        @SuppressWarnings("unchecked")
        var settings = (Map<String, String>) recording.getClass().getMethod("getSettings").invoke(recording);
        assertEquals("true", settings.get("jdk.VirtualThreadPinned#enabled"));
        assertEquals("true", settings.get("jdk.VirtualThreadPinned#stackTrace"));
        assertNotNull(settings.get("jdk.VirtualThreadPinned#threshold"));
        assertTrue(settings.get("jdk.VirtualThreadPinned#threshold").matches(thresholdRegex));
    }

    Summary stopAndInspect(Path output, String thresholdRegex, boolean requireActiveSettings) throws Exception {
        if (recording == null) {
            return new Summary(false, Instant.MIN, Instant.MAX, 0, 0, 0, 0, true, true, true);
        }
        if (requireActiveSettings) {
            assertRunningSettings(thresholdRegex);
        }
        if (!stopped) {
            recording.getClass().getMethod("stop").invoke(recording);
            stopped = true;
        }
        if (output.getParent() != null) Files.createDirectories(output.getParent());
        recording.getClass().getMethod("dump", Path.class).invoke(recording, output);
        long size = Files.size(output);
        assertTrue(size > 0 && size <= maxSizeBytes, "Unexpected JFR size: " + size);
        Instant startTime = (Instant) recording.getClass().getMethod("getStartTime").invoke(recording);
        Instant stopTime = (Instant) recording.getClass().getMethod("getStopTime").invoke(recording);
        long pinnedId = findPinnedEventTypeId();
        boolean enabled = false, stacks = false, threshold = false;
        int events = 0, pins = 0, cachedbPins = 0, dataLoss = 0;
        Class<?> recordingFileClass = Class.forName("jdk.jfr.consumer.RecordingFile");
        try (var reader = (AutoCloseable) recordingFileClass.getConstructor(Path.class).newInstance(output)) {
            var hasMore = recordingFileClass.getMethod("hasMoreEvents");
            var readEvent = recordingFileClass.getMethod("readEvent");
            while ((boolean) hasMore.invoke(reader)) {
                if (++events > 10_000) throw new AssertionError("JFR event bound exceeded");
                Object event = readEvent.invoke(reader);
                Object eventType = event.getClass().getMethod("getEventType").invoke(event);
                String name = (String) eventType.getClass().getMethod("getName").invoke(eventType);
                if ("jdk.DataLoss".equals(name)) {
                    dataLoss++;
                    if (requireActiveSettings) fail("JFR data loss invalidates pinning evidence");
                } else if ("jdk.ActiveSetting".equals(name)) {
                    long id = (long) event.getClass().getMethod("getLong", String.class).invoke(event, "id");
                    if (id == pinnedId) {
                        String setting = (String) event.getClass().getMethod("getString", String.class).invoke(event, "name");
                        String value = (String) event.getClass().getMethod("getString", String.class).invoke(event, "value");
                        enabled |= "enabled".equals(setting) && "true".equals(value);
                        stacks |= "stackTrace".equals(setting) && "true".equals(value);
                        threshold |= "threshold".equals(setting) && value != null && value.matches(thresholdRegex);
                    }
                } else if ("jdk.VirtualThreadPinned".equals(name)) {
                    pins++;
                    Object trace = event.getClass().getMethod("getStackTrace").invoke(event);
                    assertNotNull(trace, "Pinning evidence needs complete stacks");
                    @SuppressWarnings("unchecked")
                    var frames = (List<Object>) trace.getClass().getMethod("getFrames").invoke(trace);
                    if (requireActiveSettings) {
                        assertFalse(frames.isEmpty(), "Empty pinning stack invalidates evidence");
                        boolean truncated = (boolean) trace.getClass().getMethod("isTruncated").invoke(trace);
                        assertFalse(truncated, "Truncated pinning stack invalidates evidence");
                    }
                    if (hasCachedbFrame(frames, "com.reactor.cachedb.")) {
                        cachedbPins++;
                        if (requireActiveSettings) fail("CacheDB carrier pinning observed in " + output);
                    }
                }
            }
        }
        if (requireActiveSettings) {
            assertTrue(enabled && stacks && threshold, "Missing native enabled/stack/threshold settings");
        }
        return new Summary(true, startTime, stopTime, events, pins, cachedbPins, dataLoss, enabled, stacks, threshold);
    }

    @Override
    public void close() {
        closeQuietly(recording);
    }

    record Summary(boolean recorded, Instant startTime, Instant stopTime, int events, int pins, int cachedbPins,
            int dataLoss, boolean enabledObserved, boolean stackTraceObserved, boolean thresholdObserved) {}

    private static void enablePinning(Class<?> recordingClass, Object rec, Duration threshold) throws Exception {
        Object settings = recordingClass.getMethod("enable", String.class).invoke(rec, "jdk.VirtualThreadPinned");
        settings = settings.getClass().getMethod("withThreshold", Duration.class).invoke(settings, threshold);
        settings.getClass().getMethod("withStackTrace").invoke(settings);
    }

    private static boolean hasCachedbFrame(List<Object> frames, String prefix) throws Exception {
        for (Object frame : frames) {
            Object method = frame.getClass().getMethod("getMethod").invoke(frame);
            Object type = method.getClass().getMethod("getType").invoke(method);
            String typeName = (String) type.getClass().getMethod("getName").invoke(type);
            if (typeName != null && typeName.startsWith(prefix)) return true;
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
