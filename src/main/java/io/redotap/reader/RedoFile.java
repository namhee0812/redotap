package io.redotap.reader;

import io.redotap.common.RedoFormatException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/** redo 로그 파일 하나. 읽기 전용으로 열고 헤더와 블록을 읽는다. */
public final class RedoFile implements AutoCloseable {

    /** 데이터가 시작하는 블록 번호. 블록 0 과 1 은 헤더다. */
    public static final long FIRST_DATA_BLOCK = 2;

    private final Path path;
    private final FileChannel channel;
    private final RedoFileHeader header;

    private RedoFile(Path path, FileChannel channel, RedoFileHeader header) {
        this.path = path;
        this.channel = channel;
        this.header = header;
    }

    /** 파일을 열고 헤더를 읽는다. */
    public static RedoFile open(Path path) throws IOException, RedoFormatException {
        FileChannel channel = FileChannel.open(path, StandardOpenOption.READ);
        try {
            ByteBuffer probe = ByteBuffer.allocate(RedoFileHeader.PROBE_SIZE);
            readFully(channel, probe, 0, path);
            ByteOrder order = RedoFileHeader.probeByteOrder(probe);
            int blockSize = RedoFileHeader.probeBlockSize(probe, order);

            ByteBuffer block0 = ByteBuffer.allocate(blockSize);
            ByteBuffer block1 = ByteBuffer.allocate(blockSize);
            readFully(channel, block0, 0, path);
            readFully(channel, block1, blockSize, path);
            return new RedoFile(path, channel, RedoFileHeader.parse(block0, block1));
        } catch (IOException | RedoFormatException | RuntimeException e) {
            channel.close();
            throw e;
        }
    }

    public Path path() {
        return path;
    }

    public RedoFileHeader header() {
        return header;
    }

    /**
     * 데이터 블록을 앞에서부터 검사한다. 처음으로 유효하지 않은 블록을 만나면 멈춘다.
     * 쓰인 블록 수가 헤더에 있으면 거기까지, 없으면 파일에 있는 블록 끝까지 본다.
     * 헤더의 블록 수보다 파일이 짧으면 잘린 파일이므로 완료로 치지 않는다.
     */
    public ScanResult scan() throws IOException {
        BlockCursor cursor = cursor(FIRST_DATA_BLOCK);
        while (cursor.next()) {
            // 검사만 한다.
        }
        return new ScanResult(cursor.nextBlock() - FIRST_DATA_BLOCK, cursor.nextBlock(), cursor.limitBlock(),
                cursor.stopStatus(), cursor.shortRead());
    }

    /**
     * startBlock 부터 유효한 블록을 차례로 내주는 커서를 만든다.
     * 쓰인 블록 수가 헤더에 있으면 거기까지, 없으면 지금 파일에 있는 블록 끝까지가 범위다.
     */
    public BlockCursor cursor(long startBlock) throws IOException {
        long fileBlocks = channel.size() / header.blockSize();
        long limit = header.usedBlocksKnown() ? header.usedBlocks() : fileBlocks;
        return new BlockCursor(channel, header, startBlock, limit);
    }

    @Override
    public void close() throws IOException {
        channel.close();
    }

    /**
     * 검사 결과.
     *
     * @param validBlocks 유효한 데이터 블록 수
     * @param stopBlock 멈춘 블록 번호. 끝까지 봤으면 limitBlock 과 같다
     * @param limitBlock 여기 앞까지 보려고 했던 블록 번호
     * @param stopStatus 멈추게 한 블록의 상태. 끝까지 봤거나 파일이 짧아 멈췄으면 null
     * @param shortRead 파일이 기대보다 짧아서 멈췄는지
     */
    public record ScanResult(long validBlocks, long stopBlock, long limitBlock, BlockStatus stopStatus, boolean shortRead) {

        public boolean complete() {
            return stopStatus == null && !shortRead;
        }
    }

    private static void readFully(FileChannel channel, ByteBuffer dst, long position, Path path) throws IOException, RedoFormatException {
        int want = dst.remaining();
        int got = readAvailable(channel, dst, position);
        if (got < want) {
            throw new RedoFormatException("file is too short: " + path + " (need " + want + " bytes at offset " + position + ", got " + got + ")");
        }
    }

    /** dst 가 찰 때까지 또는 파일 끝까지 읽고, 읽은 바이트 수를 돌려준다. */
    static int readAvailable(FileChannel channel, ByteBuffer dst, long position) throws IOException {
        int total = 0;
        while (dst.hasRemaining()) {
            int n = channel.read(dst, position + total);
            if (n < 0) {
                break;
            }
            total += n;
        }
        return total;
    }
}
