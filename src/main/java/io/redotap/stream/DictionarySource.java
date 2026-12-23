package io.redotap.stream;

import io.redotap.dict.DictionaryLoader.DbCharsets;
import io.redotap.dict.SysDictionary;
import java.sql.SQLException;

/** 사전과 DB 문자셋을 주는 쪽. */
public interface DictionarySource {

    /** scn 시점의 사전. 대상 소유자의 테이블과, redo 에서 변경을 따라갈 사전 테이블이 들어 있다. */
    SysDictionary load(long scn) throws SQLException;

    DbCharsets charsets() throws SQLException;
}
