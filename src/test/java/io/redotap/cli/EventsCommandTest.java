package io.redotap.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.LocalDateTime;
import java.time.ZoneId;
import org.junit.jupiter.api.Test;

class EventsCommandTest {

    /** redo 의 시각 원값. 1988년부터 한 달을 31일로 쳐서 센다. */
    private static long raw(int year, int month, int day, int hour, int minute, int second) {
        return ((((((year - 1988) * 12L + month - 1) * 31 + day - 1) * 24 + hour) * 60 + minute) * 60) + second;
    }

    private static long epochNanos(int year, int month, int day, int hour, int minute, int second) {
        return LocalDateTime.of(year, month, day, hour, minute, second).atZone(ZoneId.systemDefault()).toEpochSecond()
                * 1_000_000_000L;
    }

    @Test
    void timeNanosReadsRawFieldsAsLocalTime() {
        assertEquals(epochNanos(1988, 1, 1, 0, 0, 0), EventsCommand.timeNanos(0));
        assertEquals(epochNanos(2026, 12, 23, 10, 30, 45), EventsCommand.timeNanos(raw(2026, 12, 23, 10, 30, 45)));
        assertEquals(epochNanos(2026, 12, 31, 23, 59, 59), EventsCommand.timeNanos(raw(2026, 12, 31, 23, 59, 59)));
    }
}
