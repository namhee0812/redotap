package io.redotap.txn;

import io.redotap.common.Xid;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 메모리에서 내린 트랜잭션의 연산을 두는 디렉토리와, 내리기 시작하는 기준.
 * 파일은 임시다. 다시 읽기 시작할 때는 redo 를 처음부터 읽으므로 남은 파일은 쓰지 않고 지운다.
 */
public final class TxSwap {

    private static final String SUFFIX = ".swap";

    private final Path dir;
    private final long limitBytes;
    private long files;
    private long bytesWritten;

    /** limitBytes 는 열린 트랜잭션들이 메모리에서 차지하는 크기(어림값)의 기준. 넘으면 큰 것부터 내린다. */
    public TxSwap(Path dir, long limitBytes) {
        this.dir = dir;
        this.limitBytes = limitBytes;
    }

    public Path dir() {
        return dir;
    }

    public long limitBytes() {
        return limitBytes;
    }

    /** 디렉토리를 만들고 남아 있는 파일을 전부 지운다. */
    public void clear() throws IOException {
        Files.createDirectories(dir);
        try (DirectoryStream<Path> left = Files.newDirectoryStream(dir, "*" + SUFFIX)) {
            for (Path file : left) {
                Files.deleteIfExists(file);
            }
        }
    }

    /** 지금까지 만든 파일 수. */
    public long files() {
        return files;
    }

    /** 지금까지 쓴 바이트 수. */
    public long bytesWritten() {
        return bytesWritten;
    }

    Path newFile(Xid xid) {
        files++;
        return dir.resolve(xid.usn() + "." + xid.slot() + "." + xid.sqn() + SUFFIX);
    }

    void written(long bytes) {
        bytesWritten += bytes;
    }
}
