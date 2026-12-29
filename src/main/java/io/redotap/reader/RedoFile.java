package io.redotap.reader;

import io.redotap.common.RedoFormatException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** redo 로그 파일 하나. 읽기 전용으로 열고 헤더와 블록을 읽는다. */
public final class RedoFile implements AutoCloseable {

    /** 데이터가 시작하는 블록 번호. 블록 0 과 1 은 헤더다. */
    public static final long FIRST_DATA_BLOCK = 2;

    private final BlockSource source;
    private final RedoFileHeader header;
    private final List<BlockCursor> cursors = new ArrayList<>();

    private RedoFile(BlockSource source, RedoFileHeader header) {
        this.source = source;
        this.header = header;
    }

    /** 파일을 열고 헤더를 읽는다. */
    public static RedoFile open(Path path) throws IOException, RedoFormatException {
        return open(FileBlockSource.open(path));
    }

    /** source 의 헤더를 읽는다. 실패하면 source 를 닫는다. */
    public static RedoFile open(BlockSource source) throws IOException, RedoFormatException {
        try {
            ByteBuffer block1 = ByteBuffer.allocate(source.blockSize());
            int got = source.read(1, block1);
            if (got < source.blockSize()) {
                throw new RedoFormatException("file is too short: " + source.name() + " (need " + source.blockSize()
                        + " bytes at block 1, got " + got + ")");
            }
            return new RedoFile(source, RedoFileHeader.parse(source.blockSize(), source.blockCount(), source.byteOrder(), block1));
        } catch (IOException | RedoFormatException | RuntimeException e) {
            source.close();
            throw e;
        }
    }

    /** 파일 경로나 ASM 안의 이름. */
    public String name() {
        return source.name();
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
        long limit = header.usedBlocksKnown() ? header.usedBlocks() : source.endBlock();
        BlockCursor cursor = new BlockCursor(source, header, startBlock, limit);
        cursors.add(cursor);
        return cursor;
    }

    @Override
    public void close() throws IOException {
        for (BlockCursor cursor : cursors) {
            cursor.close();
        }
        source.close();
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
}
