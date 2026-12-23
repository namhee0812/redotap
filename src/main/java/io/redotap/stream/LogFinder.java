package io.redotap.stream;

import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;

/** 로그 시퀀스 번호로 redo 파일을 찾는 쪽. */
public interface LogFinder {

    /** scn 이 든 로그의 시퀀스. 그 로그를 더는 찾을 수 없으면 예외. */
    long sequenceOf(long scn) throws SQLException;

    /** 그 시퀀스의 파일 후보. 온라인 로그가 앞에 온다. 아직 없으면 빈 목록. */
    List<Path> find(long sequence) throws SQLException;
}
