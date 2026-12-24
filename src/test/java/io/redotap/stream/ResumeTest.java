package io.redotap.stream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class ResumeTest {

    @Test
    void earlierCommitScnIsSkipped() {
        assertTrue(new Resume(100, 0L).skips(99, 50));
        assertTrue(new Resume(100, null).skips(99, 50));
    }

    @Test
    void laterCommitScnIsSent() {
        assertFalse(new Resume(100, 50L).skips(101, 2));
        assertFalse(new Resume(100, null).skips(101, 2));
    }

    @Test
    void sameCommitScnWithoutIndexIsSkipped() {
        assertTrue(new Resume(100, null).skips(100, 2));
    }

    @Test
    void transactionFullyReceivedIsSkipped() {
        assertTrue(new Resume(100, 2L).skips(100, 2));
        assertTrue(new Resume(100, 9L).skips(100, 2));
    }

    @Test
    void transactionCutInTheMiddleIsSentFromItsBegin() {
        assertFalse(new Resume(100, 1L).skips(100, 2));
        assertFalse(new Resume(100, 0L).skips(100, 2));
    }

    @Test
    void secondTransactionOfTheSameCommitScnIsJudgedByItsOwnLastIndex() {
        // 같은 커밋 SCN 의 첫 트랜잭션이 0~2, 둘째가 3~5 일 때 4 까지 받았다.
        Resume resume = new Resume(100, 4L);
        assertTrue(resume.skips(100, 2));
        assertFalse(resume.skips(100, 5));
    }

    @Test
    void indexZeroResendsOnlyTransactionsLongerThanOneMessage() {
        Resume resume = new Resume(100, 0L);
        assertTrue(resume.skips(100, 0));
        assertFalse(resume.skips(100, 1));
    }
}
