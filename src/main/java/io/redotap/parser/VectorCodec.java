package io.redotap.parser;

import java.io.DataInput;
import java.io.DataOutput;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * 변경 벡터 한 쌍을 바이트로 쓰고 다시 읽는다. 메모리에서 내린 트랜잭션의 연산을 파일에 둘 때 쓴다.
 * 읽은 벡터는 쓴 벡터와 같은 레코드 내용과 같은 필드 위치를 가진다.
 */
public final class VectorCodec {

    private static final int HAS_FIRST = 1;
    private static final int HAS_SECOND = 2;
    private static final int SAME_RECORD = 4;
    /** 벡터 한 쌍에 딸린 객체들이 힙에서 차지하는 크기의 어림값. */
    private static final int PAIR_OVERHEAD = 256;

    private VectorCodec() {
    }

    /** 두 벡터가 힙에서 차지하는 크기의 어림값. 같은 레코드에 있으면 레코드는 한 번만 센다. */
    public static long heapBytes(ChangeVector first, ChangeVector second) {
        long bytes = PAIR_OVERHEAD;
        if (first != null) {
            bytes += first.record().length() + 8L * first.fieldCount();
        }
        if (second != null) {
            bytes += 8L * second.fieldCount();
            if (first == null || second.record() != first.record()) {
                bytes += second.record().length();
            }
        }
        return bytes;
    }

    /** 둘 다 NULL 일 수 있다. */
    public static void write(DataOutput out, ChangeVector first, ChangeVector second) throws IOException {
        boolean same = first != null && second != null && first.record() == second.record();
        out.writeByte((first != null ? HAS_FIRST : 0) | (second != null ? HAS_SECOND : 0) | (same ? SAME_RECORD : 0));
        if (first != null) {
            writeRecord(out, first.record());
            writeVector(out, first);
        }
        if (second != null) {
            if (!same) {
                writeRecord(out, second.record());
            }
            writeVector(out, second);
        }
    }

    /** {@link #write} 로 쓴 한 쌍. 없던 쪽은 NULL 이다. */
    public static ChangeVector[] read(DataInput in) throws IOException {
        int flags = in.readUnsignedByte();
        ChangeVector first = null;
        ChangeVector second = null;
        if ((flags & HAS_FIRST) != 0) {
            first = readVector(in, readRecord(in));
        }
        if ((flags & HAS_SECOND) != 0) {
            second = readVector(in, (flags & SAME_RECORD) != 0 ? first.record() : readRecord(in));
        }
        return new ChangeVector[] {first, second};
    }

    private static void writeRecord(DataOutput out, RedoRecord r) throws IOException {
        out.writeLong(r.scn());
        out.writeInt(r.subScn());
        out.writeLong(r.block());
        out.writeInt(r.blockOffset());
        out.writeBoolean(r.data().order() == ByteOrder.BIG_ENDIAN);
        out.writeInt(r.length());
        byte[] bytes = new byte[r.length()];
        r.data().get(0, bytes);
        out.write(bytes);
    }

    private static RedoRecord readRecord(DataInput in) throws IOException {
        long scn = in.readLong();
        int subScn = in.readInt();
        long block = in.readLong();
        int blockOffset = in.readInt();
        ByteOrder order = in.readBoolean() ? ByteOrder.BIG_ENDIAN : ByteOrder.LITTLE_ENDIAN;
        byte[] bytes = new byte[in.readInt()];
        in.readFully(bytes);
        return new RedoRecord(scn, subScn, block, blockOffset, ByteBuffer.wrap(bytes).order(order));
    }

    private static void writeVector(DataOutput out, ChangeVector v) throws IOException {
        out.writeInt(v.offset());
        out.writeInt(v.length());
        out.writeInt(v.headerSize());
        out.writeInt(v.fieldCount());
        for (int n = 1; n <= v.fieldCount(); n++) {
            out.writeInt(v.fieldOffset(n));
            out.writeInt(v.fieldLength(n));
        }
    }

    private static ChangeVector readVector(DataInput in, RedoRecord record) throws IOException {
        int offset = in.readInt();
        int length = in.readInt();
        int headerSize = in.readInt();
        int count = in.readInt();
        int[] offsets = new int[count];
        int[] lengths = new int[count];
        for (int i = 0; i < count; i++) {
            offsets[i] = in.readInt();
            lengths[i] = in.readInt();
        }
        return ChangeVector.restored(record, offset, length, headerSize, offsets, lengths);
    }
}
