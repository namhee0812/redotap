package io.redotap.testutil;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** 행 연산 벡터에 들어가는 KDO, 보충 로그, 행 이미지 필드. 리틀 엔디안. */
public final class RowRedo {

    public static final byte[] EMPTY = new byte[0];

    private RowRedo() {
    }

    /** IRP(2), ORP(6). nulls 는 NULL 인 컬럼의 0 부터 센 위치다. sizeDelta 는 999 로 둔다. */
    public static byte[] kdoInsert(int op, long bdba, int fb, int cc, int slot, int... nulls) {
        ByteBuffer f = kdo(Math.max(48, 45 + (cc + 7) / 8), op, bdba);
        f.put(16, (byte) fb).put(18, (byte) cc).putShort(40, (short) 999).putShort(42, (short) slot);
        setNulls(f, 45, nulls);
        return f.array();
    }

    /** URP(5). */
    public static byte[] kdoUpdate(long bdba, int fb, int cc, int slot, int... nulls) {
        ByteBuffer f = kdo(Math.max(28, 26 + (cc + 7) / 8), 5, bdba);
        f.put(16, (byte) fb).putShort(20, (short) slot).put(23, (byte) cc);
        setNulls(f, 26, nulls);
        return f.array();
    }

    /** DRP(3), LKR(4). */
    public static byte[] kdoDelete(int op, long bdba, int slot) {
        ByteBuffer f = kdo(20, op, bdba);
        f.putShort(16, (short) slot);
        return f.array();
    }

    /** CFA(8). */
    public static byte[] kdoForward(long bdba, int slot) {
        ByteBuffer f = kdo(32, 8, bdba);
        f.putShort(24, (short) slot);
        return f.array();
    }

    /** QMI(11), QMD(12). */
    public static byte[] kdoMulti(int op, long bdba, int... slots) {
        ByteBuffer f = kdo(Math.max(24, 20 + slots.length * 2), op, bdba);
        f.put(18, (byte) slots.length);
        for (int i = 0; i < slots.length; i++) {
            f.putShort(20 + i * 2, (short) slots[i]);
        }
        return f.array();
    }

    private static ByteBuffer kdo(int length, int op, long bdba) {
        ByteBuffer f = le(new byte[length]);
        f.putInt(0, (int) bdba).put(10, (byte) op);
        return f;
    }

    private static void setNulls(ByteBuffer f, int at, int... nulls) {
        for (int i : nulls) {
            f.put(at + i / 8, (byte) (f.get(at + i / 8) | (1 << (i % 8))));
        }
    }

    /** 행 위치가 있는 26바이트 보충 로그 머리. */
    public static byte[] suppHead(int fb, int cc, int before, int after, long bdba, int slot) {
        ByteBuffer f = le(Arrays.copyOf(suppShortHead(fb, cc, before, after), 26));
        f.putInt(20, (int) bdba).putShort(24, (short) slot);
        return f.array();
    }

    /** 행 위치가 없는 20바이트 보충 로그 머리. */
    public static byte[] suppShortHead(int fb, int cc, int before, int after) {
        ByteBuffer f = le(new byte[20]);
        f.put(1, (byte) fb).putShort(2, (short) cc).putShort(6, (short) before).putShort(8, (short) after);
        return f.array();
    }

    /** 2바이트 값의 목록. 컬럼 번호 목록, 길이 목록, 행별 길이에 쓴다. */
    public static byte[] u16s(int... values) {
        ByteBuffer f = le(new byte[values.length * 2]);
        for (int i = 0; i < values.length; i++) {
            f.putShort(i * 2, (short) values[i]);
        }
        return f.array();
    }

    public static byte[] bytes(int... values) {
        byte[] out = new byte[values.length];
        for (int i = 0; i < values.length; i++) {
            out[i] = (byte) values[i];
        }
        return out;
    }

    public static byte[] ascii(String s) {
        return s.getBytes(StandardCharsets.US_ASCII);
    }

    private static ByteBuffer le(byte[] bytes) {
        return ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
    }
}
