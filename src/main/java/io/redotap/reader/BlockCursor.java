package io.redotap.reader;

import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * redo 파일의 블록을 앞에서부터 하나씩 검사해 내준다.
 * 유효하지 않은 블록이나 범위의 끝을 만나면 멈추고, 멈춘 이유를 알려준다.
 */
public final class BlockCursor implements AutoCloseable {

    private static final int CHUNK_BYTES = 1 << 20;
    // 쓰이고 있는 로그의 끝에서는 읽을 것이 거의 없다. 작게 읽기 시작해 블록이 이어지는 동안 늘린다.
    private static final int FIRST_FILL_BYTES = 16 << 10;

    private final BlockSource source;
    private final int blockSize;
    private final long sequence;
    private final long limitBlock;
    private final ByteBuffer buf;

    private long nextBlock;
    private int bufBlocks;
    private int bufIndex;
    private int fillBytes;
    private boolean lastFillFull;
    private ReadAhead ahead;
    private int currentOffset = -1;
    private BlockStatus stopStatus;
    private boolean shortRead;

    BlockCursor(BlockSource source, RedoFileHeader header, long startBlock, long limitBlock) {
        this.source = source;
        this.blockSize = header.blockSize();
        this.sequence = header.sequence();
        this.limitBlock = limitBlock;
        this.nextBlock = startBlock;
        this.buf = ByteBuffer.allocate(CHUNK_BYTES - CHUNK_BYTES % blockSize).order(header.byteOrder());
        this.fillBytes = FIRST_FILL_BYTES - FIRST_FILL_BYTES % blockSize;
    }

    /** 다음 블록으로 간다. 유효한 블록이 있으면 true. 한 번 false 를 내면 계속 false 다. */
    public boolean next() throws IOException {
        currentOffset = -1;
        if (stopStatus != null || shortRead || nextBlock >= limitBlock) {
            return false;
        }
        if (bufIndex >= bufBlocks) {
            bufBlocks = fill() / blockSize;
            bufIndex = 0;
            if (bufBlocks == 0) {
                shortRead = true;
                return false;
            }
        }
        int offset = bufIndex * blockSize;
        BlockStatus status = RedoBlocks.check(buf, offset, blockSize, nextBlock, sequence);
        if (status != BlockStatus.OK) {
            stopStatus = status;
            return false;
        }
        currentOffset = offset;
        bufIndex++;
        nextBlock++;
        return true;
    }

    /**
     * nextBlock 부터 버퍼를 채우고 채운 바이트 수를 돌려준다. 가장 큰 크기로 가득 채워 읽는 일이 이어지면
     * 그 뒤는 다른 스레드가 앞서 읽어 둔 것을 받는다.
     */
    private int fill() throws IOException {
        long left = (limitBlock - nextBlock) * blockSize;
        if (ahead == null && lastFillFull && fillBytes == buf.capacity() && left > buf.capacity()) {
            ahead = new ReadAhead(source, nextBlock, limitBlock, buf.capacity());
        }
        if (ahead != null) {
            return ahead.next(buf);
        }
        buf.clear();
        int want = (int) Math.min((long) fillBytes, left);
        buf.limit(want);
        int got = source.read(nextBlock, buf);
        lastFillFull = got == want && want == buf.capacity();
        fillBytes = Math.min(buf.capacity(), fillBytes * 2);
        return got;
    }

    /** 앞서 읽던 스레드가 있으면 멈춘다. 이 뒤로는 next() 를 부르지 않는다. */
    @Override
    public void close() {
        if (ahead != null) {
            ahead.close();
            ahead = null;
        }
    }

    /** 현재 블록이 들어 있는 버퍼. 다음 next() 호출 전까지만 유효하다. 위치와 한계를 바꾸지 않고 절대 위치로 읽는다. */
    public ByteBuffer buffer() {
        return buf;
    }

    /** 버퍼 안에서 현재 블록이 시작하는 위치. */
    public int offset() {
        if (currentOffset < 0) {
            throw new IllegalStateException("no current block");
        }
        return currentOffset;
    }

    /** 현재 블록의 번호. */
    public long block() {
        if (currentOffset < 0) {
            throw new IllegalStateException("no current block");
        }
        return nextBlock - 1;
    }

    public int blockSize() {
        return blockSize;
    }

    /** 다음에 읽을 블록 번호. 멈췄으면 멈추게 한 블록의 번호다. */
    public long nextBlock() {
        return nextBlock;
    }

    /** 이 번호 앞까지가 범위다. */
    public long limitBlock() {
        return limitBlock;
    }

    /** 멈추게 한 블록의 상태. 유효하지 않은 블록 때문에 멈춘 것이 아니면 null. */
    public BlockStatus stopStatus() {
        return stopStatus;
    }

    /** 범위 안인데 파일에 블록이 없어서 멈췄는지. */
    public boolean shortRead() {
        return shortRead;
    }
}
