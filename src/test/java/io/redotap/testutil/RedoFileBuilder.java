package io.redotap.testutil;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** 테스트용 가짜 redo 파일. 블록 512, 리틀 엔디안. 인스턴스는 데이터 블록에 레코드를 차례로 채운다. */
public final class RedoFileBuilder {

    public static final int BS = 512;
    public static final long SEQ = 120;
    /** newFile 이 헤더에 적는 첫 SCN. */
    public static final long FIRST_SCN = (2L << 32) + 10251433L;

    private static final int BLOCK_HEADER = 16;
    private static final int MIN_TAIL = 20;

    private final List<byte[]> blocks = new ArrayList<>();
    private int pos = BS;

    /** 블록 하나를 만든다. 체크섬 자리를 채워 접은 값이 0 이 되게 한다. */
    public static void putBlock(ByteBuffer file, long blockNo, long seq) {
        int pos = (int) (blockNo * BS);
        putBlockHeader(file, blockNo, seq);
        file.putLong(pos + 64, 0x1122334455667788L * (blockNo + 1));
        sealChecksum(file, pos);
    }

    public static void sealChecksum(ByteBuffer file, int pos) {
        file.putShort(pos + 14, (short) 0);
        long sum = 0;
        for (int i = 0; i < BS; i += 8) {
            sum ^= file.getLong(pos + i);
        }
        sum ^= sum >>> 32;
        sum ^= sum >>> 16;
        file.putShort(pos + 14, (short) sum);
    }

    /** 파일 헤더와 redo 헤더만 채운 파일. */
    public static ByteBuffer newFile(int blocks, long usedBlocks, long nextScn) {
        return newFile(blocks, usedBlocks, SEQ, FIRST_SCN, nextScn);
    }

    /** 시퀀스와 첫 SCN 을 정해서 만든다. */
    public static ByteBuffer newFile(int blocks, long usedBlocks, long seq, long firstScn, long nextScn) {
        ByteBuffer f = ByteBuffer.allocate(blocks * BS).order(ByteOrder.LITTLE_ENDIAN);
        f.put(0, (byte) 0x00).put(1, (byte) 0x22);
        f.putInt(20, BS).putInt(24, blocks).putInt(28, 0x7a7b7c7d);

        int b1 = BS;
        f.putInt(b1 + 20, 0x13140000);
        f.putInt(b1 + 24, 0x9ABCDEF0);
        f.put(b1 + 28, "O19C".getBytes(StandardCharsets.US_ASCII));
        f.put(b1 + 92, "T 0001, S 0000000120".getBytes(StandardCharsets.US_ASCII));
        f.putInt(b1 + 156, (int) usedBlocks);
        f.putShort(b1 + 176, (short) 1);
        f.putInt(b1 + 180, (int) firstScn).putShort(b1 + 186, (short) (firstScn >>> 32));
        f.putInt(b1 + 192, (int) nextScn).putShort(b1 + 198, (short) (nextScn >>> 32));
        putBlock(f, 1, seq);
        return f;
    }

    /** 24바이트 헤더 뒤에 body 를 붙인 레코드. body 길이는 4의 배수여야 유효한 길이가 된다. */
    public static byte[] record(int vld, long scn, int subScn, byte[] body) {
        return fill(new byte[24 + body.length], vld, scn, subScn, 24, body);
    }

    /** LWN 정보가 붙은 VLD 0x05 레코드. partBlocks 는 이 부분의 블록 수다. */
    public static byte[] lwnRecord(long scn, int subScn, int number, int numberMax, int partBlocks, long lwnScn,
            byte[] body) {
        byte[] out = fill(new byte[68 + body.length], 0x05, scn, subScn, 68, body);
        le(out).putShort(24, (short) number)
                .putShort(26, (short) numberMax)
                .putInt(28, partBlocks)
                .putInt(40, (int) lwnScn)
                .putShort(44, (short) (lwnScn >>> 32))
                .putInt(64, 1000);
        return out;
    }

    private static byte[] fill(byte[] out, int vld, long scn, int subScn, int headerSize, byte[] body) {
        le(out).putInt(0, out.length)
                .put(4, (byte) vld)
                .putShort(6, (short) (scn >>> 32))
                .putInt(8, (int) scn)
                .putShort(12, (short) subScn);
        System.arraycopy(body, 0, out, headerSize, body.length);
        return out;
    }

    /**
     * 변경 벡터 하나.
     *
     * @param headerSize 32, 11g 이하는 24. 24 면 conId 는 적지 않는다
     */
    public static byte[] vector(int headerSize, int layer, int code, int cls, int afn, long dba, int conId, int typ,
            byte[]... fields) {
        int tableLength = 2 * (fields.length + 1);
        int size = headerSize + align(tableLength);
        for (byte[] field : fields) {
            size += align(field.length);
        }
        byte[] out = new byte[size];
        ByteBuffer b = le(out);
        b.put(0, (byte) layer).put(1, (byte) code).putShort(2, (short) cls).putShort(4, (short) afn);
        b.putInt(8, (int) dba).put(21, (byte) typ);
        if (headerSize >= 32) {
            b.putShort(24, (short) conId);
        }
        b.putShort(headerSize, (short) tableLength);
        int at = headerSize + align(tableLength);
        for (int i = 0; i < fields.length; i++) {
            b.putShort(headerSize + (i + 1) * 2, (short) fields[i].length);
            System.arraycopy(fields[i], 0, out, at, fields[i].length);
            at += align(fields[i].length);
        }
        return out;
    }

    public static byte[] concat(byte[]... parts) {
        int size = 0;
        for (byte[] p : parts) {
            size += p.length;
        }
        byte[] out = new byte[size];
        int at = 0;
        for (byte[] p : parts) {
            System.arraycopy(p, 0, out, at, p.length);
            at += p.length;
        }
        return out;
    }

    /** 새 블록에서 시작한다. 묶음의 각 부분 앞에서 부른다. */
    public RedoFileBuilder startBlock() {
        blocks.add(new byte[BS]);
        pos = BLOCK_HEADER;
        return this;
    }

    /** 레코드를 이어 적는다. 남은 자리가 20바이트 이하면 그 자리를 FF 로 채우고 다음 블록에서 시작한다. */
    public RedoFileBuilder add(byte[] record) {
        if (pos + MIN_TAIL >= BS) {
            if (pos < BS) {
                Arrays.fill(blocks.get(blocks.size() - 1), pos, BS, (byte) 0xFF);
            }
            startBlock();
        }
        int done = 0;
        while (done < record.length) {
            if (pos == BS) {
                startBlock();
            }
            int n = Math.min(record.length - done, BS - pos);
            System.arraycopy(record, done, blocks.get(blocks.size() - 1), pos, n);
            done += n;
            pos += n;
        }
        return this;
    }

    /** 길이 0 을 남기고 블록의 나머지를 FF 로 채운다. 현재 블록에 4바이트 이상 남아 있어야 한다. */
    public RedoFileBuilder zeroLength() {
        Arrays.fill(blocks.get(blocks.size() - 1), pos + 4, BS, (byte) 0xFF);
        pos = BS;
        return this;
    }

    /** 채운 블록까지를 쓰인 블록으로 하는 파일을 쓴다. */
    public Path write(Path path, long nextScn) throws IOException {
        return write(path, SEQ, FIRST_SCN, nextScn);
    }

    /** 시퀀스와 첫 SCN 을 정해서 쓴다. */
    public Path write(Path path, long seq, long firstScn, long nextScn) throws IOException {
        int total = 2 + blocks.size();
        ByteBuffer f = newFile(total, total, seq, firstScn, nextScn);
        for (int i = 0; i < blocks.size(); i++) {
            long blockNo = 2 + i;
            int at = (int) (blockNo * BS);
            f.put(at, blocks.get(i));
            putBlockHeader(f, blockNo, seq);
            sealChecksum(f, at);
        }
        Files.write(path, f.array());
        return path;
    }

    private static void putBlockHeader(ByteBuffer file, long blockNo, long seq) {
        int pos = (int) (blockNo * BS);
        file.put(pos, (byte) 0x01).put(pos + 1, (byte) 0x22);
        file.putInt(pos + 4, (int) blockNo);
        file.putInt(pos + 8, (int) seq);
    }

    private static ByteBuffer le(byte[] bytes) {
        return ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
    }

    private static int align(int length) {
        return (length + 3) & ~3;
    }
}
