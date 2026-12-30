package io.redotap.stream;

import java.io.IOException;
import java.io.Reader;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;

/**
 * 다시 시작할 때 필요한 상태. 위치는 파일 하나에, 사전은 그 옆의 파일에 둔다.
 * 쓸 때는 임시 파일에 쓰고 디스크에 내린 뒤 이름을 바꾼다. 쓰는 도중에 죽어도 이전 상태나 새 상태 중 하나가 온전히 남는다.
 */
public final class Checkpoint {

    private static final long NONE = -1;
    private static final String KEY_START = "start.sequence";
    private static final String KEY_THREAD = "start.thread.";
    private static final String KEY_DICT = "dictionary.scn";
    private static final String KEY_SCN = "confirmed.scn";
    private static final String KEY_IDX = "confirmed.idx";

    /**
     * 다시 읽기 시작할 자리.
     *
     * @param sequence 이 시퀀스의 로그부터 읽는다
     * @param scn 사전이 나타내는 시점. 커밋 SCN 이 이 값 이하인 트랜잭션의 사전 변경은 이미 들어 있다
     * @param dictionary 저장된 사전. 없으면 NULL
     * @param threads redo 스레드가 여럿일 때 스레드 번호마다 읽기 시작할 시퀀스. 하나면 NULL.
     *        있을 때 sequence 는 이 시퀀스들의 합이라, 어느 스레드든 앞으로 가면 커진다
     */
    public record Restart(long sequence, long scn, byte[] dictionary, Map<Integer, Long> threads) {

        public Restart(long sequence, long scn, byte[] dictionary) {
            this(sequence, scn, dictionary, null);
        }

        /** 스레드마다 읽기 시작할 시퀀스로 만든다. */
        public static Restart ofThreads(Map<Integer, Long> threads, long scn, byte[] dictionary) {
            long sum = 0;
            for (long sequence : threads.values()) {
                sum += sequence;
            }
            return new Restart(sum, scn, dictionary, Map.copyOf(threads));
        }
    }

    private final Path path;
    private long startSequence = NONE;
    /** 스레드가 여럿일 때 스레드마다의 시작 시퀀스. 하나면 NULL. */
    private Map<Integer, Long> startThreads;
    private long dictionaryScn = NONE;
    private Resume confirmed;

    /** 파일이 있으면 읽는다. */
    public Checkpoint(Path path) throws IOException {
        this.path = path.toAbsolutePath();
        if (!Files.exists(this.path)) {
            return;
        }
        Properties p = new Properties();
        try (Reader in = Files.newBufferedReader(this.path, StandardCharsets.US_ASCII)) {
            p.load(in);
        }
        try {
            startSequence = Long.parseLong(p.getProperty(KEY_START, Long.toString(NONE)));
            for (String key : p.stringPropertyNames()) {
                if (key.startsWith(KEY_THREAD)) {
                    if (startThreads == null) {
                        startThreads = new TreeMap<>();
                    }
                    startThreads.put(Integer.parseInt(key.substring(KEY_THREAD.length())), Long.parseLong(p.getProperty(key)));
                }
            }
            dictionaryScn = Long.parseLong(p.getProperty(KEY_DICT, Long.toString(NONE)));
            if (p.getProperty(KEY_SCN) != null) {
                confirmed = new Resume(Long.parseLong(p.getProperty(KEY_SCN)), Long.parseLong(p.getProperty(KEY_IDX)));
            }
        } catch (NumberFormatException e) {
            throw new IOException("checkpoint file has a value that is not a number: " + this.path);
        }
    }

    /** 다시 읽기 시작할 자리. 아직 정해지지 않았으면 NULL. */
    public synchronized Restart restart() throws IOException {
        if (startSequence == NONE) {
            return null;
        }
        return new Restart(startSequence, dictionaryScn,
                dictionaryScn == NONE ? null : Files.readAllBytes(dictionaryFile(dictionaryScn)),
                startThreads == null ? null : Map.copyOf(startThreads));
    }

    /** 받는 쪽이 확인한 마지막 위치. 없으면 NULL. */
    public synchronized Resume confirmed() {
        return confirmed;
    }

    /** 다시 읽기 시작할 자리를 옮긴다. 시퀀스가 지금보다 뒤일 때만 옮긴다. */
    public synchronized void restart(Restart to) throws IOException {
        if (advance(to)) {
            save();
            dropOtherDictionaries();
        }
    }

    /** 확인받은 위치를 적는다. to 가 있고 시퀀스가 지금보다 뒤면 다시 읽기 시작할 자리도 같이 옮긴다. */
    public synchronized void confirm(Resume position, Restart to) throws IOException {
        boolean moved = to != null && advance(to);
        confirmed = position;
        save();
        if (moved) {
            dropOtherDictionaries();
        }
    }

    /** 사전 파일을 먼저 쓴다. 위치 파일이 가리키는 사전은 항상 있다. */
    private boolean advance(Restart to) throws IOException {
        if (to.sequence() <= startSequence) {
            return false;
        }
        Files.createDirectories(path.getParent());
        write(dictionaryFile(to.scn()), to.dictionary());
        startSequence = to.sequence();
        startThreads = to.threads() == null ? null : new TreeMap<>(to.threads());
        dictionaryScn = to.scn();
        return true;
    }

    private Path dictionaryFile(long scn) {
        return path.resolveSibling(path.getFileName() + ".dict-" + scn);
    }

    private void dropOtherDictionaries() throws IOException {
        Path keep = dictionaryFile(dictionaryScn);
        try (DirectoryStream<Path> files = Files.newDirectoryStream(path.getParent(), path.getFileName() + ".dict-*")) {
            for (Path file : files) {
                if (!file.equals(keep)) {
                    Files.deleteIfExists(file);
                }
            }
        }
    }

    private void save() throws IOException {
        StringBuilder text = new StringBuilder();
        text.append(KEY_START).append('=').append(startSequence).append('\n');
        if (startThreads != null) {
            for (Map.Entry<Integer, Long> e : startThreads.entrySet()) {
                text.append(KEY_THREAD).append(e.getKey()).append('=').append(e.getValue()).append('\n');
            }
        }
        text.append(KEY_DICT).append('=').append(dictionaryScn).append('\n');
        if (confirmed != null) {
            text.append(KEY_SCN).append('=').append(confirmed.scn()).append('\n');
            text.append(KEY_IDX).append('=').append(confirmed.idx()).append('\n');
        }
        Files.createDirectories(path.getParent());
        write(path, text.toString().getBytes(StandardCharsets.US_ASCII));
    }

    private static void write(Path file, byte[] bytes) throws IOException {
        Path temp = file.resolveSibling(file.getFileName() + ".tmp");
        try (FileChannel channel = FileChannel.open(temp, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING)) {
            ByteBuffer buffer = ByteBuffer.wrap(bytes);
            while (buffer.hasRemaining()) {
                channel.write(buffer);
            }
            channel.force(true);
        }
        Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }
}
