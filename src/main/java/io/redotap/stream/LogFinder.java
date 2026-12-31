package io.redotap.stream;

import io.redotap.common.RedoFormatException;
import io.redotap.reader.RedoFile;
import java.io.IOException;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;

/** 로그 시퀀스 번호로 redo 파일을 찾는 쪽. */
public interface LogFinder {

    /** scn 이 든 로그의 시퀀스. 그 로그를 더는 찾을 수 없으면 예외. */
    long sequenceOf(long scn) throws SQLException;

    /** 지금 쓰이고 있는 로그의 시퀀스. */
    long currentSequence() throws SQLException;

    /** 지금 열려 있는 트랜잭션 중 가장 먼저 시작한 것의 시작 SCN. 없으면 0. */
    long oldestOpenScn() throws SQLException;

    /** 그 시퀀스의 파일 후보. 온라인 로그가 앞에 온다. 아직 없으면 빈 목록. */
    List<Path> find(long sequence) throws SQLException;

    /** find 가 준 후보를 연다. */
    default RedoFile open(Path path) throws IOException, RedoFormatException {
        return RedoFile.open(path);
    }

    /** DB 의 redo 스레드 번호. 인스턴스가 하나면 스레드도 하나다. */
    default List<Integer> threads() throws SQLException {
        return List.of(1);
    }

    /**
     * 이 스레드가 닫혀 있고 sequence 부터의 로그가 없으면, 그것을 확인하기 전에 읽은 DB 의 현재 SCN 을 준다. 아니면 -1.
     * 닫힌 스레드가 다시 열려 쓰는 redo 의 SCN 은 이 값보다 크다.
     */
    default long closedScn(long sequence) throws SQLException {
        return -1;
    }

    /**
     * 이 스레드를 쓰는 인스턴스가 스스로 답한 현재 SCN. 그 인스턴스가 열려 있지 않거나 물을 수 없으면 -1.
     * 그 인스턴스가 이 뒤에 만드는 redo 의 SCN 은 이 값보다 작지 않다.
     */
    default long instanceScn() throws SQLException {
        return -1;
    }

    /** thread 의 로그만 찾는 것. 읽는 스레드마다 하나씩 만들어 쓴다. */
    default LogFinder forThread(int thread) {
        return this;
    }

    /** 읽기를 멈출 때 부른다. open 이 붙잡고 있는 것이 있으면 놓는다. */
    default void release() {
    }
}
