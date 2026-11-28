package com.reactor.cachedb.starter;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

/** Standalone current-main J0 qualification: no F3 enrollment class or function library is required. */
@EnabledIfSystemProperty(named="cachedb.snapshot.redis",matches="true")
@Timeout(60)
class CacheRepositoryInitializationVirtualThreadRedisTest {
    record ConstructionIO(String phase, boolean virtual, boolean constructor, boolean completed, List<String> frames) {}

    @Test void actualUnprotectedRootConstructorsParkOnRedisWithoutPinningCarriers() throws Exception {
        Path settingsPath = Path.of(System.getProperty("cachedb.j0.jfr.settings", "../tools/ci/virtual-threads.jfc"));
        Path directory = Path.of(System.getProperty("cachedb.j0.jfr.output", "target/repository-initialization-jfr"));
        Files.createDirectories(directory);
        Path output = directory.resolve("unprotected-construction.jfr");
        var parked = new AtomicInteger();
        var recordedIo = new ConcurrentLinkedQueue<ConstructionIO>();
        JfrPinningRecorder.Summary summary;
        try (var recording = JfrPinningRecorder.startFromSettings(settingsPath, Duration.ofSeconds(20), 32L * 1024 * 1024)) {
            for (String phase : List.of("unprotected-a", "unprotected-b")) {
                try (var f = new CacheRepositoryInitializationRedisTest.Fixture()) {
                    var metadata = f.register("UnprotectedConstructor");
                    f.operations.reenter.set(() -> {
                        boolean virtual = Thread.currentThread().isVirtual();
                        List<String> frames = StackWalker.getInstance().walk(stream -> stream
                                .map(frame -> frame.getClassName() + "#" + frame.getMethodName())
                                .toList());
                        boolean constructor = frames.contains(DefaultCacheSession.class.getName() + "#createRepository");
                        assertTrue(virtual);
                        assertTrue(constructor);
                        boolean completed = false;
                        try {
                            // Real bounded Redis socket parking; no shared server pause or synthetic pin event.
                            assertNull(f.client.blpop(0.08d, f.prefix + ":empty-jfr-probe"));
                            parked.incrementAndGet();
                            completed = true;
                        } finally {
                            recordedIo.add(new ConstructionIO(phase, virtual, constructor, completed, frames));
                        }
                    });
                    var task = new FutureTask<>(() -> {
                        assertTrue(Thread.currentThread().isVirtual());
                        var repository = f.repository(metadata, com.reactor.cachedb.core.cache.CachePolicy.defaults());
                        assertSame(repository, f.repository(metadata, com.reactor.cachedb.core.cache.CachePolicy.defaults()));
                        return repository;
                    });
                    var thread = Thread.ofVirtual().name("cachedb-j0-" + phase).start(task);
                    try {
                        assertNotNull(task.get(5, TimeUnit.SECONDS));
                    } finally {
                        if (!thread.join(Duration.ofSeconds(5))) throw new AssertionError("Physical JFR constructor did not exit");
                    }
                    assertEquals(0, f.source.calls.get());
                }
            }
            assertEquals(2, parked.get());
            summary = recording.stopAndInspect(output, "20 ms", false);
        }
        var phases = new TreeSet<String>();
        for (var event : recordedIo) {
            assertTrue(event.virtual());
            assertTrue(event.constructor());
            assertTrue(event.completed());
            assertTrue(phases.add(event.phase()));
            assertTrue(event.frames().contains(DefaultCacheSession.class.getName() + "#createRepository"));
        }
        assertEquals(Set.of("unprotected-a", "unprotected-b"), phases);
        assertEquals(0, summary.dataLoss());
        Files.writeString(directory.resolve("unprotected-construction.json"),
                "{\"virtualConstructors\":2,\"realRedisParkingCalls\":2,"
                        + "\"pinThresholdMillis\":20,\"pins\":" + summary.pins()
                        + ",\"cachedbPins\":" + summary.cachedbPins()
                        + ",\"dataLoss\":" + summary.dataLoss() + "}\n");
        System.out.println("J0_UNPROTECTED_CONSTRUCTION phases=" + phases
                + " realRedisParkingCalls=2 pins=" + summary.pins()
                + " cachedbPins=" + summary.cachedbPins()
                + " dataLoss=" + summary.dataLoss());
        assertEquals(0, summary.cachedbPins(), "Actual CacheDB constructor carrier pinning; see JFR");
    }
}
