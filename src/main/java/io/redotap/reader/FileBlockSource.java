package io.redotap.reader;

import io.redotap.common.RedoFormatException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/** 파일 시스템에 있는 redo 로그. */
final class FileBlockSource implements BlockSource {

    private final Path path;
    private final FileChannel channel;
    private final int blockSize;
    private final long blockCount;
    private final ByteOrder byteOrder;

    private FileBlockSource(Path path, FileChannel channel, int blockSize, long blockCount, ByteOrder byteOrder) {
        this.path = path;
        this.channel = channel;
        this.blockSize = blockSize;
        this.blockCount = blockCount;
        this.byteOrder = byteOrder;
    }

    /** 파일을 읽기 전용으로 열고 블록 0 에서 블록 크기와 바이트 순서를 읽는다. */
    static FileBlockSource open(Path path) throws IOException, RedoFormatException {
        FileChannel channel = FileChannel.open(path, StandardOpenOption.READ);
        try {
            ByteBuffer probe = ByteBuffer.allocate(RedoFileHeader.PROBE_SIZE);
            int got = readAvailable(channel, probe, 0);
            if (got < RedoFileHeader.PROBE_SIZE) {
                throw new RedoFormatException("file is too short: " + path + " (need " + RedoFileHeader.PROBE_SIZE
                        + " bytes at offset 0, got " + got + ")");
            }
            ByteOrder order = RedoFileHeader.probeByteOrder(probe);
            int blockSize = RedoFileHeader.probeBlockSize(probe, order);
            return new FileBlockSource(path, channel, blockSize, RedoFileHeader.probeBlockCount(probe, order), order);
        } catch (IOException | RedoFormatException | RuntimeException e) {
            channel.close();
            throw e;
        }
    }

    @Override
    public String name() {
        return path.toString();
    }

    @Override
    public int blockSize() {
        return blockSize;
    }

    @Override
    public long blockCount() {
        return blockCount;
    }

    @Override
    public ByteOrder byteOrder() {
        return byteOrder;
    }

    @Override
    public long endBlock() throws IOException {
        return channel.size() / blockSize;
    }

    @Override
    public int read(long block, ByteBuffer dst) throws IOException {
        return readAvailable(channel, dst, block * blockSize);
    }

    @Override
    public void close() throws IOException {
        channel.close();
    }

    /** dst 가 찰 때까지 또는 파일 끝까지 읽고, 읽은 바이트 수를 돌려준다. */
    private static int readAvailable(FileChannel channel, ByteBuffer dst, long position) throws IOException {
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
