package io.redotap.stream;

import java.io.IOException;
import java.io.Reader;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Properties;

/**
 * 다시 시작할 때 필요한 상태를 파일 하나에 둔다. 쓸 때는 임시 파일에 쓰고 디스크에 내린 뒤 이름을 바꾼다.
 * 쓰는 도중에 죽어도 이전 내용이나 새 내용 중 하나가 온전히 남는다.
 */
public final class Checkpoint {

    /** 읽기를 시작할 시퀀스가 정해지지 않았다는 표시. */
    public static final long NO_SEQUENCE = -1;

    private static final String KEY_START = "start.sequence";
    private static final String KEY_SCN = "confirmed.scn";
    private static final String KEY_IDX = "confirmed.idx";

    private final Path path;
    private long startSequence = NO_SEQUENCE;
    private Resume confirmed;

    /** 파일이 있으면 읽는다. */
    public Checkpoint(Path path) throws IOException {
        this.path = path;
        if (!Files.exists(path)) {
            return;
        }
        Properties p = new Properties();
        try (Reader in = Files.newBufferedReader(path, StandardCharsets.US_ASCII)) {
            p.load(in);
        }
        try {
            startSequence = Long.parseLong(p.getProperty(KEY_START, Long.toString(NO_SEQUENCE)));
            if (p.getProperty(KEY_SCN) != null) {
                confirmed = new Resume(Long.parseLong(p.getProperty(KEY_SCN)), Long.parseLong(p.getProperty(KEY_IDX)));
            }
        } catch (NumberFormatException e) {
            throw new IOException("checkpoint file has a value that is not a number: " + path);
        }
    }

    /** 이 시퀀스의 로그부터 읽으면 확인받은 위치 뒤의 트랜잭션이 전부 온전히 나온다. */
    public synchronized long startSequence() {
        return startSequence;
    }

    /** 받는 쪽이 확인한 마지막 위치. 없으면 NULL. */
    public synchronized Resume confirmed() {
        return confirmed;
    }

    public synchronized void startSequence(long sequence) throws IOException {
        startSequence = sequence;
        save();
    }

    /** 확인받은 위치와, 그에 따라 앞으로 간 시작 시퀀스를 같이 적는다. 시작 시퀀스는 뒤로 가지 않는다. */
    public synchronized void confirm(Resume position, long newStartSequence) throws IOException {
        confirmed = position;
        startSequence = Math.max(startSequence, newStartSequence);
        save();
    }

    private void save() throws IOException {
        StringBuilder text = new StringBuilder();
        text.append(KEY_START).append('=').append(startSequence).append('\n');
        if (confirmed != null) {
            text.append(KEY_SCN).append('=').append(confirmed.scn()).append('\n');
            text.append(KEY_IDX).append('=').append(confirmed.idx()).append('\n');
        }
        Path parent = path.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path temp = path.resolveSibling(path.getFileName() + ".tmp");
        try (FileChannel channel = FileChannel.open(temp, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING)) {
            ByteBuffer buffer = ByteBuffer.wrap(text.toString().getBytes(StandardCharsets.US_ASCII));
            while (buffer.hasRemaining()) {
                channel.write(buffer);
            }
            channel.force(true);
        }
        Files.move(temp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }
}
