package io.redotap.parser;

import io.redotap.common.RedoFormatException;
import io.redotap.common.Scn;
import io.redotap.reader.BlockCursor;
import io.redotap.reader.RedoBlocks;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 블록에서 레코드를 잘라 LWN 단위로 모은다.
 * 묶음 하나가 끝까지 읽힌 뒤에만 정렬해서 내준다. 묶음 안에서는 SCN 순서가 뒤섞여 있을 수 있다.
 */
public final class LwnReader {

    /** 레코드 하나의 길이 상한. 깨진 길이 값으로 메모리를 잡지 않기 위한 값이다. */
    static final int MAX_RECORD_LENGTH = 64 << 20;

    // LWN 정보의 위치. 레코드 시작 기준.
    private static final int LWN_OFF_NUMBER = 24;
    private static final int LWN_OFF_NUMBER_MAX = 26;
    private static final int LWN_OFF_BLOCKS = 28;
    private static final int LWN_OFF_SCN = 40;
    private static final int LWN_OFF_TIMESTAMP = 64;

    // 블록에 남은 자리가 이 값 이하면 그 블록에서 새 레코드가 시작하지 않는다.
    private static final int MIN_TAIL_FOR_RECORD = 20;

    private final BlockCursor cursor;
    private final int blockSize;

    private long lwnEndBlock;
    private int lwnCount;
    private int lwnCountMax;
    private long groupStartBlock;
    private long groupScn;
    private long groupTimestamp;
    private List<RedoRecord> records = new ArrayList<>();

    private byte[] current;
    private int currentFilled;

    /** cursor 는 LWN 이 시작하는 블록에 맞춰져 있어야 한다. 파일의 첫 데이터 블록이 그렇다. */
    public LwnReader(BlockCursor cursor) {
        this.cursor = cursor;
        this.blockSize = cursor.blockSize();
        this.lwnEndBlock = cursor.nextBlock();
    }

    /** 다음 묶음을 내준다. 블록이 더 없어 묶음을 완성하지 못하면 null. 그때 읽다 만 부분은 {@link #partial()} 로 안다. */
    public Lwn next() throws IOException, RedoFormatException {
        while (cursor.next()) {
            ByteBuffer buf = cursor.buffer();
            int base = cursor.offset();
            long block = cursor.block();

            if (block == lwnEndBlock) {
                readLwnHeader(buf, base, block);
            }
            readRecords(buf, base, block);

            if (block + 1 == lwnEndBlock && lwnCount == lwnCountMax) {
                if (current != null) {
                    throw new RedoFormatException("record continues past the end of lwn at block " + lwnEndBlock);
                }
                List<RedoRecord> done = records;
                Collections.sort(done);
                records = new ArrayList<>();
                lwnCount = 0;
                return new Lwn(groupStartBlock, lwnEndBlock, groupScn, groupTimestamp, Collections.unmodifiableList(done));
            }
        }
        return null;
    }

    /** 완성하지 못한 묶음의 블록을 읽은 상태인지. */
    public boolean partial() {
        return lwnCount > 0;
    }

    /** 다음 묶음이 시작하는 블록 번호. 완성된 묶음까지만 반영한다. */
    public long nextLwnBlock() {
        return lwnCount > 0 ? groupStartBlock : lwnEndBlock;
    }

    private void readLwnHeader(ByteBuffer buf, int base, long block) throws RedoFormatException {
        if (current != null) {
            throw new RedoFormatException("record continues into lwn start at block " + block);
        }
        int rec = base + RedoBlocks.HEADER_SIZE;
        if ((buf.get(rec + RedoRecord.OFF_VLD) & 0x04) == 0) {
            throw new RedoFormatException("no lwn header at block " + block);
        }
        int number = buf.getShort(rec + LWN_OFF_NUMBER) & 0xFFFF;
        int numberMax = buf.getShort(rec + LWN_OFF_NUMBER_MAX) & 0xFFFF;
        long blocks = buf.getInt(rec + LWN_OFF_BLOCKS) & 0xFFFF_FFFFL;
        if (blocks == 0) {
            throw new RedoFormatException("lwn at block " + block + " has zero blocks");
        }
        if (lwnCount == 0) {
            if (numberMax == 0) {
                throw new RedoFormatException("lwn at block " + block + " has zero parts");
            }
            groupStartBlock = block;
            lwnCountMax = numberMax;
        } else if (numberMax != lwnCountMax) {
            throw new RedoFormatException("lwn at block " + block + " has parts " + number + "/" + numberMax + ", expected max " + lwnCountMax);
        }
        groupScn = Scn.read(buf, rec + LWN_OFF_SCN);
        groupTimestamp = buf.getInt(rec + LWN_OFF_TIMESTAMP) & 0xFFFF_FFFFL;
        lwnCount++;
        lwnEndBlock = block + blocks;
    }

    private void readRecords(ByteBuffer buf, int base, long block) throws RedoFormatException {
        int pos = RedoBlocks.HEADER_SIZE;
        while (pos < blockSize) {
            if (current == null) {
                if (pos + MIN_TAIL_FOR_RECORD >= blockSize) {
                    return;
                }
                long length = buf.getInt(base + pos) & 0xFFFF_FFFFL;
                if (length == 0) {
                    return;
                }
                if (length < RedoRecord.HEADER_SIZE || length > MAX_RECORD_LENGTH || (length & 3) != 0) {
                    throw new RedoFormatException("record length " + length + " is not valid at block " + block + " offset " + pos);
                }
                long scn = Scn.of(buf.getShort(base + pos + RedoRecord.OFF_SCN_HIGH), buf.getInt(base + pos + RedoRecord.OFF_SCN_LOW));
                int subScn = buf.getShort(base + pos + RedoRecord.OFF_SUB_SCN) & 0xFFFF;
                current = new byte[(int) length];
                currentFilled = 0;
                records.add(new RedoRecord(scn, subScn, block, pos, ByteBuffer.wrap(current).order(buf.order())));
            }
            int n = Math.min(current.length - currentFilled, blockSize - pos);
            buf.get(base + pos, current, currentFilled, n);
            currentFilled += n;
            pos += n;
            if (currentFilled == current.length) {
                current = null;
            }
        }
    }
}
