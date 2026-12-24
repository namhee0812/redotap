package io.redotap.testutil;

import static io.redotap.testutil.RedoFileBuilder.vector;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** 트랜잭션 조립에 쓰는 가짜 변경 벡터. 19c 형식이고 컨테이너 번호는 하나로 고정한다. */
public final class TxRedo {

    private static final int CON_ID = 3;

    private TxRedo() {
    }

    /** 5.2 */
    public static byte[] begin(int usn, int slot, long sqn) {
        ByteBuffer f = field(32);
        f.putShort(0, (short) slot).putInt(4, (int) sqn);
        return make(5, 2, usnClass(usn), f.array());
    }

    /** 5.4. flag 0x04 면 롤백으로 끝난 것이다. */
    public static byte[] commit(int usn, int slot, long sqn, int flag) {
        ByteBuffer f = field(20);
        f.putShort(0, (short) slot).putInt(4, (int) sqn).put(16, (byte) flag);
        return make(5, 4, usnClass(usn), f.array());
    }

    /** 행 연산의 5.1. 데이터 객체 번호는 obj + 1 이다. */
    public static byte[] undo(int usn, int slot, long sqn, long obj, long blockAddress) {
        ByteBuffer id = field(20);
        id.putShort(8, (short) usn).putShort(10, (short) slot).putInt(12, (int) sqn);
        ByteBuffer address = field(16);
        address.putInt(0, (int) blockAddress);
        return make(5, 1, usnClass(usn), id.array(), head(obj, slot, 0), new byte[0], address.array());
    }

    /** 행 값을 담은 5.1. rest 는 KDO 필드와 그 뒤 필드들이다. 데이터 객체 번호는 obj + 1 이다. */
    public static byte[] undoWith(int usn, int slot, long sqn, long obj, byte[]... rest) {
        ByteBuffer id = field(20);
        id.putShort(8, (short) usn).putShort(10, (short) slot).putInt(12, (int) sqn);
        byte[][] fields = new byte[3 + rest.length][];
        fields[0] = id.array();
        fields[1] = head(obj, slot, 0);
        fields[2] = new byte[0];
        System.arraycopy(rest, 0, fields, 3, rest.length);
        return make(5, 1, usnClass(usn), fields);
    }

    /** 행 값을 담은 11.x. rest 는 KDO 필드와 그 뒤 필드들이다. */
    public static byte[] rowWith(int code, byte[]... rest) {
        byte[][] fields = new byte[1 + rest.length][];
        fields[0] = new byte[4];
        System.arraycopy(rest, 0, fields, 1, rest.length);
        return make(11, code, 1, fields);
    }

    /** 5.6 또는 5.11. code 는 6 또는 11. */
    public static byte[] rollback(int code, int usn, int slot, long obj) {
        return make(5, code, usnClass(usn), head(obj, slot, 0));
    }

    /** 11.x 행 연산. */
    public static byte[] row(int code, long blockAddress, int rows) {
        ByteBuffer f = field(20);
        // +16 은 행 조각 플래그다. 머리 조각 표시를 켜 둔다.
        f.putInt(0, (int) blockAddress).put(16, (byte) 0x2C).put(18, (byte) rows);
        return make(11, code, 1, new byte[4], f.array());
    }

    /** 10.2 인덱스 연산. */
    public static byte[] index() {
        return make(10, 2, 1, new byte[4]);
    }

    /** undo 머리 24바이트. 되돌리는 대상은 행 연산이다. */
    public static byte[] head(long obj, int slot, int flags) {
        ByteBuffer f = field(24);
        f.putInt(0, (int) obj).putInt(4, (int) obj + 1).put(16, (byte) 0x0B).put(17, (byte) 0x01).put(18, (byte) slot)
                .putShort(20, (short) flags);
        return f.array();
    }

    public static int usnClass(int usn) {
        return 15 + usn * 2;
    }

    /**
     * 24.1. 문장 하나를 담은 DDL. seq 와 count 가 둘 다 1 이면 온전한 문장이다.
     * sql 뒤에 0 을 붙여 넣는다. obj 가 음수면 객체 번호 필드를 비운다.
     */
    public static byte[] ddl(int usn, int slot, long sqn, int type, int seq, int count, String owner, String name,
            long obj, byte[] sql) {
        ByteBuffer head = field(24);
        head.putShort(4, (short) usn).putShort(6, (short) slot).putInt(8, (int) sqn).putShort(12, (short) type)
                .putShort(14, (short) 2).putShort(18, (short) seq).putShort(20, (short) count);
        byte[] text = java.util.Arrays.copyOf(sql, sql.length + 1);
        byte[] none = new byte[0];
        byte[] number = obj < 0 ? none : field(4).putInt(0, (int) obj).array();
        return make(24, 1, 0, head.array(), owner.getBytes(java.nio.charset.StandardCharsets.US_ASCII), none, none, none,
                none, none, text, owner.getBytes(java.nio.charset.StandardCharsets.US_ASCII),
                name.getBytes(java.nio.charset.StandardCharsets.US_ASCII), none, number);
    }

    /** 여러 벡터로 나뉜 DDL 문장의 첫 조각. 글은 주는 그대로 담는다. */
    public static byte[] ddlFirst(int usn, int slot, long sqn, int type, int count, String owner, String name, long obj,
            byte[] text) {
        ByteBuffer head = field(24);
        head.putShort(4, (short) usn).putShort(6, (short) slot).putInt(8, (int) sqn).putShort(12, (short) type)
                .putShort(18, (short) 1).putShort(20, (short) count);
        byte[] none = new byte[0];
        return make(24, 1, 0, head.array(), owner.getBytes(java.nio.charset.StandardCharsets.US_ASCII), none, none, none,
                none, none, text, owner.getBytes(java.nio.charset.StandardCharsets.US_ASCII),
                name.getBytes(java.nio.charset.StandardCharsets.US_ASCII), none, field(4).putInt(0, (int) obj).array());
    }

    /** 여러 벡터로 나뉜 DDL 문장의 이어지는 조각. 마지막 조각의 글은 0 으로 끝나야 한다. */
    public static byte[] ddlNext(int usn, int slot, long sqn, int type, int seq, int count, byte[] text) {
        ByteBuffer head = field(24);
        head.putShort(4, (short) usn).putShort(6, (short) slot).putInt(8, (int) sqn).putShort(12, (short) type)
                .putShort(16, (short) 1).putShort(18, (short) seq).putShort(20, (short) count);
        return make(24, 1, 0, head.array(), text);
    }

    private static byte[] make(int layer, int code, int cls, byte[]... fields) {
        return vector(32, layer, code, cls, 4, 5, CON_ID, 0, fields);
    }

    private static ByteBuffer field(int length) {
        return ByteBuffer.wrap(new byte[length]).order(ByteOrder.LITTLE_ENDIAN);
    }
}
