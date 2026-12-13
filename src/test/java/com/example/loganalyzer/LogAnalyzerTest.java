package com.example.loganalyzer;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.LongAdder;
import org.junit.jupiter.api.Test;

class LogAnalyzerTest {
    @Test
    void parsesUtcOffsetTimestampAsUtcInstant() {
        Instant parsed = LogAnalyzer.parseTimestamp("2026-12-12T12:00:01+02:00");

        assertEquals(Instant.parse("2026-12-12T10:00:01Z"), parsed);
    }

    @Test
    void countsWarningAsWarnAndUnknownLinesAsUnclassified() {
        ConcurrentMap<String, LongAdder> counts = new ConcurrentHashMap<>();
        ConcurrentMap<Long, LongAdder> windows = new ConcurrentHashMap<>();
        LongAdder total = new LongAdder();
        LongAdder missing = new LongAdder();

        LogAnalyzer.processLine(
                "2026-12-12T10:00:01Z warning cache miss",
                30, counts, windows, total, missing);
        LogAnalyzer.processLine(
                "unstructured legacy entry",
                30, counts, windows, total, missing);

        assertEquals(1, counts.get("WARN").sum());
        assertEquals(1, counts.get("UNCLASSIFIED").sum());
        assertEquals(2, total.sum());
        assertEquals(1, missing.sum());
    }

    @Test
    void assignsErrorsToEpochAlignedFixedWindows() {
        ConcurrentMap<String, LongAdder> counts = new ConcurrentHashMap<>();
        ConcurrentMap<Long, LongAdder> windows = new ConcurrentHashMap<>();
        LongAdder total = new LongAdder();
        LongAdder missing = new LongAdder();

        LogAnalyzer.processLine(
                "2026-12-12T10:00:29Z ERROR first",
                30, counts, windows, total, missing);
        LogAnalyzer.processLine(
                "2026-12-12T10:00:30Z FATAL second",
                30, counts, windows, total, missing);

        assertEquals(1, windows.get(59902320L).sum());
        assertEquals(1, windows.get(59902321L).sum());
    }
}
