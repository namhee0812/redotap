package io.redotap.reader;

import io.redotap.common.RedoFormatException;
import io.redotap.common.Scn;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

/**
 * redo 파일의 블록 0(파일 헤더)과 블록 1(redo 헤더)에서 읽은 값.
 *
 * @param blockSize 블록 크기(바이트)
 * @param blockCount 파일 헤더에 적힌 블록 수
 * @param byteOrder 파일의 바이트 순서
 * @param sequence 로그 시퀀스 번호
 * @param version redo 버전 원값. 최상위 바이트가 메이저 버전이다
 * @param dbId DBID
 * @param dbName DB 이름
 * @param description 헤더의 설명 문자열
 * @param usedBlocks 쓰인 블록 수. 정해지지 않았으면 {@link #USED_BLOCKS_UNKNOWN}
 * @param thread redo thread 번호
 * @param firstScn 이 파일의 첫 SCN
 * @param nextScn 다음 파일의 첫 SCN. 정해지지 않았으면 {@link Scn#NONE}
 * @param resetlogsCandidate resetlogs 식별값으로 추정되는 자리의 원값
 * @param activationCandidate activation 값으로 추정되는 자리의 원값
 */
public record RedoFileHeader(
        int blockSize,
        long blockCount,
        ByteOrder byteOrder,
        long sequence,
        long version,
        long dbId,
        String dbName,
        String description,
        long usedBlocks,
        int thread,
        long firstScn,
        long nextScn,
        long resetlogsCandidate,
        long activationCandidate) {

    /** 쓰인 블록 수가 아직 정해지지 않았다는 표시. 쓰는 중인 온라인 로그가 이 값이다. */
    public static final long USED_BLOCKS_UNKNOWN = 0xFFFF_FFFFL;

    private static final int ENDIAN_LITTLE = 0x7a7b7c7d;
    private static final int ENDIAN_BIG = 0x7d7c7b7a;

    // 블록 0 안의 위치
    private static final int F_BLOCK_SIZE = 20;
    private static final int F_BLOCK_COUNT = 24;
    private static final int F_ENDIAN = 28;

    // 블록 1 안의 위치 (블록 헤더 16바이트 포함)
    private static final int R_VERSION = 20;
    private static final int R_DBID = 24;
    private static final int R_DBNAME = 28;
    private static final int R_DBNAME_LEN = 8;
    private static final int R_ACTIVATION = 52;
    private static final int R_DESCRIPTION = 92;
    private static final int R_DESCRIPTION_LEN = 63;
    private static final int R_USED_BLOCKS = 156;
    private static final int R_RESETLOGS = 160;
    private static final int R_THREAD = 176;
    private static final int R_FIRST_SCN_LOW = 180;
    private static final int R_NEXT_SCN_LOW = 192;

    /** 파일 헤더를 읽는 데 필요한 최소 바이트 수. */
    static final int PROBE_SIZE = 32;

    /** 메이저 버전. 19c 는 19. */
    public int majorVersion() {
        return (int) (version >>> 24);
    }

    public boolean usedBlocksKnown() {
        return usedBlocks != USED_BLOCKS_UNKNOWN;
    }

    /** 파일 맨 앞 바이트에서 바이트 순서를 판정한다. */
    static ByteOrder probeByteOrder(ByteBuffer block0) throws RedoFormatException {
        if (block0.get(0) != 0x00 || !RedoBlocks.isKnownPlatformByte(block0.get(1))) {
            throw new RedoFormatException(String.format("file signature %02x %02x is not a redo log", block0.get(0), block0.get(1)));
        }
        int marker = block0.duplicate().order(ByteOrder.LITTLE_ENDIAN).getInt(F_ENDIAN);
        if (marker == ENDIAN_LITTLE) {
            return ByteOrder.LITTLE_ENDIAN;
        }
        if (marker == ENDIAN_BIG) {
            return ByteOrder.BIG_ENDIAN;
        }
        throw new RedoFormatException(String.format("endian marker 0x%08x is not recognized", marker));
    }

    /** 파일 맨 앞 바이트에서 블록 크기를 읽는다. */
    static int probeBlockSize(ByteBuffer block0, ByteOrder order) throws RedoFormatException {
        int size = block0.duplicate().order(order).getInt(F_BLOCK_SIZE);
        if (size != 512 && size != 1024 && size != 4096) {
            throw new RedoFormatException("block size " + size + " is not 512, 1024 or 4096");
        }
        return size;
    }

    /** 파일 맨 앞 바이트에서 블록 수를 읽는다. */
    static long probeBlockCount(ByteBuffer block0, ByteOrder order) {
        return u32(block0.duplicate().order(order), F_BLOCK_COUNT);
    }

    /** 블록 1 의 블록 번호 자리로 바이트 순서를 판정한다. 블록 0 을 읽을 수 없는 곳에서 쓴다. */
    static ByteOrder byteOrderOfBlock1(ByteBuffer block1) throws RedoFormatException {
        for (ByteOrder order : new ByteOrder[] {ByteOrder.LITTLE_ENDIAN, ByteOrder.BIG_ENDIAN}) {
            if (RedoBlocks.blockNumber(block1.duplicate().order(order), 0) == 1) {
                return order;
            }
        }
        throw new RedoFormatException("redo header block number is not 1 in either byte order");
    }

    /** 파일 헤더에서 얻는 세 값과 블록 1 의 내용으로 헤더를 만든다. */
    static RedoFileHeader parse(int blockSize, long blockCount, ByteOrder order, ByteBuffer block1) throws RedoFormatException {
        ByteBuffer b1 = block1.duplicate().order(order);

        if (b1.get(0) != 0x01 || !RedoBlocks.isKnownPlatformByte(b1.get(1))) {
            throw new RedoFormatException(String.format("redo header signature %02x %02x is not valid", b1.get(0), b1.get(1)));
        }
        if (RedoBlocks.blockNumber(b1, 0) != 1) {
            throw new RedoFormatException("redo header block number is " + RedoBlocks.blockNumber(b1, 0) + ", expected 1");
        }
        if (!RedoBlocks.checksumOk(b1, 0, blockSize)) {
            throw new RedoFormatException("redo header checksum does not match");
        }

        long version = u32(b1, R_VERSION);
        // 12c 부터 SCN 상위 16비트가 2바이트 뒤로 옮겨졌다.
        int scnHighShift = (version >>> 24) >= 12 ? 6 : 4;
        long firstScn = Scn.of(b1.getShort(R_FIRST_SCN_LOW + scnHighShift), u32(b1, R_FIRST_SCN_LOW));
        long nextScn = Scn.of(b1.getShort(R_NEXT_SCN_LOW + scnHighShift), u32(b1, R_NEXT_SCN_LOW));

        return new RedoFileHeader(
                blockSize,
                blockCount,
                order,
                RedoBlocks.sequence(b1, 0),
                version,
                u32(b1, R_DBID),
                text(b1, R_DBNAME, R_DBNAME_LEN),
                text(b1, R_DESCRIPTION, R_DESCRIPTION_LEN),
                u32(b1, R_USED_BLOCKS),
                b1.getShort(R_THREAD) & 0xFFFF,
                firstScn,
                nextScn,
                u32(b1, R_RESETLOGS),
                u32(b1, R_ACTIVATION));
    }

    private static long u32(ByteBuffer buf, int pos) {
        return buf.getInt(pos) & 0xFFFF_FFFFL;
    }

    /** 고정 길이 자리의 문자열을 읽는다. NUL 에서 끊고 뒤쪽 공백을 뗀다. */
    private static String text(ByteBuffer buf, int pos, int maxLen) {
        byte[] raw = new byte[maxLen];
        buf.get(pos, raw);
        int len = 0;
        while (len < maxLen && raw[len] != 0) {
            len++;
        }
        return new String(raw, 0, len, StandardCharsets.US_ASCII).stripTrailing();
    }
}
