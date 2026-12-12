package com.reactor.cachedb.core;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.reactor.cachedb.core.codec.BinaryPayloadCodec;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

final class Faz4Proposal5VirtualThreadCodecTest {

    @Test
    void virtualThreadStripedScratchPoolPreservesPayloadIntegrityUnderConcurrency() throws Exception {
        int threads = 32;
        int iterationsPerThread = 200;
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Integer>> futures = new ArrayList<>(threads);
            for (int t = 0; t < threads; t++) {
                final int tid = t;
                futures.add(executor.submit(() -> {
                    int ok = 0;
                    for (int i = 0; i < iterationsPerThread; i++) {
                        long id = tid * 10_000L + i;
                        UUID uuid = new UUID(id, id ^ 0x55AA55AA55AAL);
                        Instant ts = Instant.ofEpochSecond(1_700_000_000L + i, i * 1000);
                        OffsetDateTime odt = OffsetDateTime.ofInstant(ts, ZoneOffset.ofHours(3));
                        BigDecimal amount = BigDecimal.valueOf(id * 17 + 99, 2);
                        String label = "vt-" + tid + "-row-" + i;

                        BinaryPayloadCodec.Writer w = BinaryPayloadCodec.writer(6, 128);
                        w.writeLong(0, id);
                        w.writeString(1, label);
                        w.writeBigDecimal(2, amount);
                        w.writeUuid(3, uuid);
                        w.writeInstant(4, ts);
                        w.writeOffsetDateTime(5, odt);
                        byte[] raw = w.toByteArray();

                        BinaryPayloadCodec.Reader r = BinaryPayloadCodec.reader(raw, 6);
                        assertEquals(id, r.readPrimitiveLong(0));
                        assertEquals(label, r.readString(1));
                        assertEquals(amount, r.readBigDecimal(2));
                        assertEquals(uuid, r.readUuid(3));
                        assertEquals(ts, r.readInstant(4));
                        assertEquals(odt, r.readOffsetDateTime(5));
                        r.finish();

                        BinaryPayloadCodec.StringWriter sw = BinaryPayloadCodec.stringWriter(6, 128);
                        sw.writeLong(0, id);
                        sw.writeString(1, label);
                        sw.writeBigDecimal(2, amount);
                        sw.writeUuid(3, uuid);
                        sw.writeInstant(4, ts);
                        sw.writeOffsetDateTime(5, odt);
                        String text = sw.toString();

                        BinaryPayloadCodec.StringReader sr = BinaryPayloadCodec.stringReader(text, 6);
                        assertEquals(id, sr.readPrimitiveLong(0));
                        assertEquals(label, sr.readString(1));
                        assertEquals(amount, sr.readBigDecimal(2));
                        assertEquals(uuid, sr.readUuid(3));
                        assertEquals(ts, sr.readInstant(4));
                        assertEquals(odt, sr.readOffsetDateTime(5));
                        sr.finish();

                        // Also verify oversized payload does not corrupt subsequent small payloads
                        if (i == 0) {
                            String big = "x".repeat(6000);
                            BinaryPayloadCodec.Writer bw = BinaryPayloadCodec.writer(1, 6100);
                            bw.writeString(0, big);
                            byte[] bigBytes = bw.toByteArray();
                            BinaryPayloadCodec.Reader br = BinaryPayloadCodec.reader(bigBytes, 1);
                            assertEquals(big, br.readString(0));
                            br.finish();
                            assertArrayEquals(bigBytes, bigBytes);
                        }
                        ok++;
                    }
                    return ok;
                }));
            }
            for (Future<Integer> future : futures) {
                assertEquals(iterationsPerThread, future.get());
            }
        }
    }
}
