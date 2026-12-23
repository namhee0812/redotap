package io.redotap.stream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.redotap.output.MessageBuilder.Message;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class ResumeTest {

    /** 커밋 SCN 이 scn 이고 순번이 first 부터 last 까지인 트랜잭션. */
    private static List<Message> tx(long scn, long first, long last) {
        List<Message> out = new ArrayList<>();
        for (long i = first; i <= last; i++) {
            out.add(new Message(scn, i, "{}"));
        }
        return out;
    }

    @Test
    void earlierCommitScnIsSkipped() {
        assertTrue(new Resume(100, 0L).skips(tx(99, 0, 50)));
        assertTrue(new Resume(100, null).skips(tx(99, 0, 50)));
    }

    @Test
    void laterCommitScnIsSent() {
        assertFalse(new Resume(100, 50L).skips(tx(101, 0, 2)));
        assertFalse(new Resume(100, null).skips(tx(101, 0, 2)));
    }

    @Test
    void sameCommitScnWithoutIndexIsSkipped() {
        assertTrue(new Resume(100, null).skips(tx(100, 0, 2)));
    }

    @Test
    void transactionFullyReceivedIsSkipped() {
        assertTrue(new Resume(100, 2L).skips(tx(100, 0, 2)));
        assertTrue(new Resume(100, 9L).skips(tx(100, 0, 2)));
    }

    @Test
    void transactionCutInTheMiddleIsSentFromItsBegin() {
        assertFalse(new Resume(100, 1L).skips(tx(100, 0, 2)));
        assertFalse(new Resume(100, 0L).skips(tx(100, 0, 2)));
    }

    @Test
    void secondTransactionOfTheSameCommitScnIsJudgedByItsOwnLastIndex() {
        // 같은 커밋 SCN 의 첫 트랜잭션이 0~2, 둘째가 3~5 일 때 4 까지 받았다.
        Resume resume = new Resume(100, 4L);
        assertTrue(resume.skips(tx(100, 0, 2)));
        assertFalse(resume.skips(tx(100, 3, 5)));
    }

    @Test
    void indexZeroResendsOnlyTransactionsLongerThanOneMessage() {
        Resume resume = new Resume(100, 0L);
        assertTrue(resume.skips(tx(100, 0, 0)));
        assertFalse(resume.skips(tx(100, 0, 1)));
    }
}
