package io.redotap.stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.redotap.parser.Lwn;
import io.redotap.parser.RedoRecord;
import io.redotap.parser.TestRecords;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class ThreadMergerTest {

    private final List<String> out = new ArrayList<>();

    private static Lwn lwn(long scn, long... recordScns) {
        List<RedoRecord> records = new ArrayList<>();
        for (long s : recordScns) {
            records.add(TestRecords.record(s, new byte[0]));
        }
        return new Lwn(0, 0, scn, scn * 10, records);
    }

    private void drain(ThreadMerger merger) throws Exception {
        merger.drain((thread, time, record) -> out.add(thread + ":" + record.scn()));
    }

    @Test
    void oneThreadPassesEverythingStraightThrough() throws Exception {
        ThreadMerger merger = new ThreadMerger(List.of(1));
        merger.add(1, lwn(10, 10, 11, 11));
        drain(merger);
        assertEquals(List.of("1:10", "1:11", "1:11"), out);
        assertEquals(0, merger.pending());
    }

    @Test
    void aRecordWaitsUntilTheOtherThreadIsPastItsScn() throws Exception {
        ThreadMerger merger = new ThreadMerger(List.of(1, 2));
        merger.add(1, lwn(10, 10, 12));
        drain(merger);
        // 스레드 2 가 아직 아무것도 주지 않았다.
        assertEquals(List.of(), out);
        merger.add(2, lwn(11, 11));
        drain(merger);
        // 스레드 2 의 11 은 스레드 1 의 다음 것이 12 라서 나가고, 12 는 스레드 2 가 12 에 닿아야 나간다.
        assertEquals(List.of("1:10", "2:11"), out);
        merger.add(2, lwn(12));
        drain(merger);
        assertEquals(List.of("1:10", "2:11", "1:12"), out);
    }

    @Test
    void theSameScnGoesLowerThreadFirst() throws Exception {
        ThreadMerger merger = new ThreadMerger(List.of(1, 2));
        merger.add(2, lwn(20, 20, 20));
        merger.add(1, lwn(20));
        drain(merger);
        // 스레드 1 의 확정 SCN 이 20 과 같을 뿐이라 20 이 더 올 수 있다.
        assertEquals(List.of(), out);
        merger.add(1, lwn(20, 20));
        merger.add(1, lwn(21));
        drain(merger);
        assertEquals(List.of("1:20", "2:20", "2:20"), out);
    }

    @Test
    void theHigherThreadOnlyHasToReachTheSameScn() throws Exception {
        ThreadMerger merger = new ThreadMerger(List.of(1, 2));
        merger.add(1, lwn(20, 20));
        merger.add(2, lwn(20));
        drain(merger);
        assertEquals(List.of("1:20"), out);
    }

    @Test
    void anEndedThreadIsNotWaitedFor() throws Exception {
        ThreadMerger merger = new ThreadMerger(List.of(1, 2));
        merger.add(1, lwn(10, 10, 30));
        merger.add(2, lwn(5, 20));
        drain(merger);
        // 20 은 스레드 1 의 다음 것(30)보다 앞이라 나간다. 30 은 스레드 2 가 더 줄 수 있어 남는다.
        assertEquals(List.of("1:10", "2:20"), out);
        assertEquals(1, merger.pending());
        merger.end(2);
        drain(merger);
        assertEquals(List.of("1:10", "2:20", "1:30"), out);
        assertEquals(0, merger.pending());
        assertThrows(IllegalStateException.class, () -> merger.add(2, lwn(40)));
    }

    @Test
    void behindNamesTheThreadToReadNext() {
        ThreadMerger merger = new ThreadMerger(List.of(2, 1));
        assertEquals(1, merger.behind());
        merger.add(1, lwn(10));
        assertEquals(2, merger.behind());
        merger.add(2, lwn(15));
        assertEquals(1, merger.behind());
        merger.end(1);
        assertEquals(2, merger.behind());
        merger.end(2);
        assertEquals(-1, merger.behind());
    }

    @Test
    void aRecordBelowItsOwnThreadsConfirmedScnIsCounted() {
        ThreadMerger merger = new ThreadMerger(List.of(1, 2));
        merger.add(1, lwn(10, 10));
        merger.add(1, lwn(20, 5, 20));
        assertEquals(1, merger.lateRecords());
        assertThrows(IllegalArgumentException.class, () -> merger.add(3, lwn(1)));
    }

    @Test
    void confirmingAClosedThreadLetsTheOtherThreadOut() throws Exception {
        ThreadMerger merger = new ThreadMerger(List.of(1, 2));
        merger.add(1, lwn(10, 10, 20, 30));
        drain(merger);
        assertEquals(List.of(), out);
        merger.confirm(2, 20);
        drain(merger);
        // 번호가 큰 스레드가 20 까지 확정됐으니 20 까지 나간다.
        assertEquals(List.of("1:10", "1:20"), out);
        merger.confirm(2, 15);
        drain(merger);
        assertEquals(List.of("1:10", "1:20"), out);
        // 다시 열린 스레드의 레코드는 확정한 값보다 뒤다.
        merger.add(2, lwn(25, 25));
        merger.add(2, lwn(31));
        drain(merger);
        assertEquals(List.of("1:10", "1:20", "2:25", "1:30"), out);
        assertEquals(0, merger.lateRecords());
    }
}
