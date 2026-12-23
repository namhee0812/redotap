package io.redotap.reader;

import java.nio.ByteBuffer;

/** redo 블록의 16바이트 헤더를 읽고 검사한다. */
public final class RedoBlocks {

    /** 블록 헤더 크기. */
    public static final int HEADER_SIZE = 16;

    private static final int OFF_BLOCK_NUMBER = 4;
    private static final int OFF_SEQUENCE = 8;

    private RedoBlocks() {
    }

    /** 서명의 둘째 바이트가 알려진 플랫폼 값인지 본다. */
    static boolean isKnownPlatformByte(byte b) {
        return b == 0x22 || b == 0x42;
    }

    /** 블록 번호를 읽는다. buf 의 바이트 순서는 파일의 바이트 순서여야 한다. */
    public static long blockNumber(ByteBuffer buf, int pos) {
        return buf.getInt(pos + OFF_BLOCK_NUMBER) & 0xFFFF_FFFFL;
    }

    /** 블록에 적힌 시퀀스를 읽는다. */
    public static long sequence(ByteBuffer buf, int pos) {
        return buf.getInt(pos + OFF_SEQUENCE) & 0xFFFF_FFFFL;
    }

    /**
     * 체크섬을 검사한다. 블록 전체를 8바이트씩 XOR 해서 16비트로 접은 값이 0 이면 맞다.
     * 저장된 체크섬 자리도 포함해서 접으므로 바이트 순서와 무관하다.
     */
    public static boolean checksumOk(ByteBuffer buf, int pos, int blockSize) {
        long sum = 0;
        for (int i = 0; i < blockSize; i += 8) {
            sum ^= buf.getLong(pos + i);
        }
        sum ^= sum >>> 32;
        sum ^= sum >>> 16;
        return (sum & 0xFFFF) == 0;
    }

    /**
     * 데이터 블록을 검사한다. 시퀀스를 체크섬보다 먼저 본다.
     * 아직 쓰이지 않은 자리에는 이전 시퀀스의 멀쩡한 블록이 남아 있기 때문이다.
     * 재사용되는 파일에서 같은 자리의 블록 번호는 같으므로 블록 번호는 시퀀스보다 먼저 봐도 된다.
     */
    public static BlockStatus check(ByteBuffer buf, int pos, int blockSize, long expectedBlock, long expectedSequence) {
        if (buf.get(pos) != 0x01 || !isKnownPlatformByte(buf.get(pos + 1))) {
            return BlockStatus.BAD_SIGNATURE;
        }
        if (blockNumber(buf, pos) != expectedBlock) {
            return BlockStatus.BAD_BLOCK_NUMBER;
        }
        long seq = sequence(buf, pos);
        if (seq < expectedSequence) {
            return BlockStatus.NOT_WRITTEN;
        }
        if (seq > expectedSequence) {
            return BlockStatus.OVERWRITTEN;
        }
        if (!checksumOk(buf, pos, blockSize)) {
            return BlockStatus.BAD_CHECKSUM;
        }
        return BlockStatus.OK;
    }
}
