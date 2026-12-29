package io.redotap.reader;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** redo 로그 하나의 블록을 번호로 읽어 오는 곳. */
public interface BlockSource extends Closeable {

    /** 오류 문구에 쓸 이름. */
    String name();

    int blockSize();

    /** 파일 헤더에 적힌 블록 수. 블록 0 은 세지 않는다. */
    long blockCount();

    ByteOrder byteOrder();

    /** 지금 읽을 수 있는 블록 번호의 끝. 마지막 블록 번호보다 1 크다. */
    long endBlock() throws IOException;

    /**
     * block 부터 dst 의 남은 자리만큼 읽는다. 남은 자리는 블록 크기의 배수여야 한다.
     * 읽을 수 있는 끝에 닿으면 거기까지만 읽는다.
     *
     * @return 읽은 바이트 수
     */
    int read(long block, ByteBuffer dst) throws IOException;
}
