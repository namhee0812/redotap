package io.redotap.parser;

import java.nio.ByteBuffer;

/** redo 레코드 하나. 블록 헤더를 걷어내고 이어 붙인 바이트를 가진다. */
public final class RedoRecord implements Comparable<RedoRecord> {

    /** 레코드 헤더 크기. */
    public static final int HEADER_SIZE = 24;
    /** LWN 정보가 붙은 레코드 헤더 크기. */
    public static final int LWN_HEADER_SIZE = 68;

    static final int OFF_VLD = 4;
    static final int OFF_SCN_HIGH = 6;
    static final int OFF_SCN_LOW = 8;
    static final int OFF_SUB_SCN = 12;

    private static final int VLD_VALID = 0x01;
    private static final int VLD_LWN_HEADER = 0x04;

    private final long scn;
    private final int subScn;
    private final long block;
    private final int blockOffset;
    private final ByteBuffer data;

    RedoRecord(long scn, int subScn, long block, int blockOffset, ByteBuffer data) {
        this.scn = scn;
        this.subScn = subScn;
        this.block = block;
        this.blockOffset = blockOffset;
        this.data = data;
    }

    public long scn() {
        return scn;
    }

    public int subScn() {
        return subScn;
    }

    /** 레코드가 시작하는 블록 번호. */
    public long block() {
        return block;
    }

    /** 그 블록 안에서 레코드가 시작하는 위치. */
    public int blockOffset() {
        return blockOffset;
    }

    /** 레코드 전체 길이(헤더 포함). */
    public int length() {
        return data.capacity();
    }

    /** 레코드 바이트. 파일의 바이트 순서로 맞춰져 있다. 절대 위치로만 읽는다. */
    public ByteBuffer data() {
        return data;
    }

    public int vld() {
        return data.get(OFF_VLD) & 0xFF;
    }

    /** 변경 벡터를 담은 유효한 레코드인지. 아니면 내용을 해석하지 않는다. */
    public boolean valid() {
        return (vld() & VLD_VALID) != 0;
    }

    public boolean hasLwnHeader() {
        return (vld() & VLD_LWN_HEADER) != 0;
    }

    /** 변경 벡터가 시작하는 위치. */
    public int headerSize() {
        return hasLwnHeader() ? LWN_HEADER_SIZE : HEADER_SIZE;
    }

    /** 처리 순서. SCN, SubSCN, 파일 위치 순이다. */
    @Override
    public int compareTo(RedoRecord o) {
        int c = Long.compareUnsigned(scn, o.scn);
        if (c == 0) {
            c = Integer.compare(subScn, o.subScn);
        }
        if (c == 0) {
            c = Long.compare(block, o.block);
        }
        if (c == 0) {
            c = Integer.compare(blockOffset, o.blockOffset);
        }
        return c;
    }
}
