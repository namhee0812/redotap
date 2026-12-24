package io.redotap.parser;

import io.redotap.common.RedoFormatException;
import io.redotap.common.Scn;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/** 레코드 안의 변경 벡터 하나. 헤더 값과 필드의 위치를 가진다. 필드 내용은 해석하지 않는다. */
public final class ChangeVector {

    private static final int TYP_ENCRYPTED = 0x80;

    private final RedoRecord record;
    private final int offset;
    private final int length;
    private final int headerSize;
    private final int[] fieldOffsets;
    private final int[] fieldLengths;

    private ChangeVector(RedoRecord record, int offset, int length, int headerSize, int[] fieldOffsets, int[] fieldLengths) {
        this.record = record;
        this.offset = offset;
        this.length = length;
        this.headerSize = headerSize;
        this.fieldOffsets = fieldOffsets;
        this.fieldLengths = fieldLengths;
    }

    /** 저장해 둔 값으로 다시 만든다. 검사하지 않는다. */
    static ChangeVector restored(RedoRecord record, int offset, int length, int headerSize, int[] fieldOffsets,
            int[] fieldLengths) {
        return new ChangeVector(record, offset, length, headerSize, fieldOffsets, fieldLengths);
    }

    /** 벡터 헤더의 길이. */
    int headerSize() {
        return headerSize;
    }

    /**
     * 레코드의 변경 벡터를 전부 잘라낸다. 유효하지 않은 레코드는 빈 목록이다.
     *
     * @param majorVersion redo 의 메이저 버전. 12 부터 변경 벡터 헤더가 8바이트 길다
     */
    public static List<ChangeVector> parseAll(RedoRecord record, int majorVersion) throws RedoFormatException {
        if (!record.valid()) {
            return new ArrayList<>();
        }
        return parseUnchecked(record, majorVersion);
    }

    /** 유효 표시를 보지 않고 잘라낸다. 유효하지 않은 레코드의 내용을 조사할 때만 쓴다. */
    public static List<ChangeVector> parseUnchecked(RedoRecord record, int majorVersion) throws RedoFormatException {
        List<ChangeVector> out = new ArrayList<>();
        ByteBuffer d = record.data();
        int total = record.length();
        int header = majorVersion >= 12 ? 32 : 24;
        int pos = record.headerSize();
        if (pos > total) {
            throw error(record, "record length " + total + " is smaller than its header " + pos);
        }
        while (pos < total) {
            if (pos + header + 2 > total) {
                throw error(record, "field length table at " + (pos + header) + " is outside of record length " + total);
            }
            int tableLength = d.getShort(pos + header) & 0xFFFF;
            if (tableLength < 2) {
                throw error(record, "field length table size " + tableLength + " is not valid at " + (pos + header));
            }
            int count = (tableLength - 2) / 2;
            int size = header + ((tableLength + 2) & ~3);
            if (pos + size > total) {
                throw error(record, "field length table at " + (pos + header) + " size " + tableLength + " is outside of record length " + total);
            }
            int[] offsets = new int[count];
            int[] lengths = new int[count];
            for (int i = 0; i < count; i++) {
                int len = d.getShort(pos + header + (i + 1) * 2) & 0xFFFF;
                offsets[i] = pos + size;
                lengths[i] = len;
                size += (len + 3) & ~3;
                if (pos + size > total) {
                    throw error(record, "field " + (i + 1) + " of vector at " + pos + " is outside of record length " + total);
                }
            }
            out.add(new ChangeVector(record, pos, size, header, offsets, lengths));
            pos += size;
        }
        return out;
    }

    private static RedoFormatException error(RedoRecord r, String what) {
        return new RedoFormatException("block " + r.block() + " offset " + r.blockOffset() + ": " + what);
    }

    public RedoRecord record() {
        return record;
    }

    /** 레코드 안에서 이 벡터가 시작하는 위치. */
    public int offset() {
        return offset;
    }

    /** 벡터 전체 길이. */
    public int length() {
        return length;
    }

    public int layer() {
        return record.data().get(offset) & 0xFF;
    }

    public int code() {
        return record.data().get(offset + 1) & 0xFF;
    }

    /** 계층을 상위 바이트, 번호를 하위 바이트로 합친 값. 11.2 는 0x0B02. */
    public int opCode() {
        return (layer() << 8) | code();
    }

    /** 블록 클래스. */
    public int blockClass() {
        return record.data().getShort(offset + 2) & 0xFFFF;
    }

    /** undo 세그먼트 번호. undo 블록이 아니면 -1. */
    public int usn() {
        int cls = blockClass();
        return cls >= 15 ? (cls - 15) / 2 : -1;
    }

    /** 절대 파일 번호. */
    public int afn() {
        return record.data().getInt(offset + 4) & 0xFFFF;
    }

    /** 데이터 블록 주소. */
    public long dba() {
        return record.data().getInt(offset + 8) & 0xFFFF_FFFFL;
    }

    /** 벡터 헤더의 SCN. 블록 버전의 SCN 이고 커밋 SCN 이 아니다. */
    public long vectorScn() {
        return Scn.read(record.data(), offset + 12);
    }

    public int seq() {
        return record.data().get(offset + 20) & 0xFF;
    }

    /** 암호화 비트를 뗀 typ 값. */
    public int typ() {
        return record.data().get(offset + 21) & 0xFF & ~TYP_ENCRYPTED;
    }

    /** 암호화된 테이블스페이스의 벡터인지. 그러면 필드 내용을 읽을 수 없다. */
    public boolean encrypted() {
        return (record.data().get(offset + 21) & TYP_ENCRYPTED) != 0;
    }

    /** 컨테이너 번호. 12 보다 낮은 버전은 0. */
    public int conId() {
        return headerSize >= 32 ? record.data().getShort(offset + 24) & 0xFFFF : 0;
    }

    /** 필드 수. 길이 테이블은 세지 않는다. */
    public int fieldCount() {
        return fieldOffsets.length;
    }

    /** n 번째 필드가 레코드 안에서 시작하는 위치. n 은 1 부터다. */
    public int fieldOffset(int n) {
        return fieldOffsets[n - 1];
    }

    /** 필드 안의 1바이트 값. n 은 1 부터, at 은 필드 시작 기준이다. */
    public int u8(int n, int at) {
        return record.data().get(fieldOffsets[n - 1] + at) & 0xFF;
    }

    /** 필드 안의 2바이트 값. */
    public int u16(int n, int at) {
        return record.data().getShort(fieldOffsets[n - 1] + at) & 0xFFFF;
    }

    /** 필드 안의 4바이트 값. */
    public long u32(int n, int at) {
        return record.data().getInt(fieldOffsets[n - 1] + at) & 0xFFFF_FFFFL;
    }

    /** 필드 안의 바이트를 복사해 돌려준다. 범위가 필드를 벗어나면 예외. */
    public byte[] bytes(int n, int at, int length) throws RedoFormatException {
        if (at < 0 || length < 0 || at + length > fieldLengths[n - 1]) {
            throw new RedoFormatException("field " + n + " of vector " + OpCodes.toString(opCode()) + " is "
                    + fieldLengths[n - 1] + " bytes, cannot take " + length + " at " + at);
        }
        byte[] out = new byte[length];
        record.data().get(fieldOffsets[n - 1] + at, out);
        return out;
    }

    /** n 번째 필드의 길이. n 은 1 부터다. */
    public int fieldLength(int n) {
        return fieldLengths[n - 1];
    }
}
