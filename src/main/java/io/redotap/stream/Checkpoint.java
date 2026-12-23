package io.redotap.stream;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;

/**
 * 받는 쪽이 확인한 위치를 파일 하나에 둔다. 쓸 때는 임시 파일에 쓰고 디스크에 내린 뒤 이름을 바꾼다.
 * 쓰는 도중에 죽어도 이전 내용이나 새 내용 중 하나가 온전히 남는다.
 */
public final class Checkpoint {

    private final Path path;

    public Checkpoint(Path path) {
        this.path = path;
    }

    /** 저장된 위치. 파일이 없으면 NULL. */
    public Resume load() throws IOException {
        if (!Files.exists(path)) {
            return null;
        }
        String[] words = Files.readString(path, StandardCharsets.US_ASCII).trim().split("\\s+");
        try {
            if (words.length == 2) {
                return new Resume(Long.parseLong(words[0]), Long.parseLong(words[1]));
            }
        } catch (NumberFormatException e) {
            // 아래에서 같은 오류로 낸다.
        }
        throw new IOException("checkpoint file is not two numbers: " + path);
    }

    public void save(Resume position) throws IOException {
        Path temp = path.resolveSibling(path.getFileName() + ".tmp");
        Path parent = path.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        byte[] text = (position.scn() + " " + position.idx() + "\n").getBytes(StandardCharsets.US_ASCII);
        try (FileChannel channel = FileChannel.open(temp, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING)) {
            ByteBuffer buffer = ByteBuffer.wrap(text);
            while (buffer.hasRemaining()) {
                channel.write(buffer);
            }
            channel.force(true);
        }
        Files.move(temp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }
}
