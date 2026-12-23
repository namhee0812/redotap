package io.redotap.parser;

/** 변경 벡터의 연산 코드. 계층을 상위 바이트, 번호를 하위 바이트로 쓴다. */
public final class OpCodes {

    public static final int UNDO = 0x0501;
    public static final int BEGIN = 0x0502;
    public static final int COMMIT = 0x0504;
    public static final int ROLLBACK_UNDO = 0x0506;
    public static final int ROLLBACK_UNDO_2 = 0x050B;
    public static final int SESSION_INFO = 0x0513;
    public static final int SESSION_INFO_2 = 0x0514;

    public static final int ROW_INSERT = 0x0B02;
    public static final int ROW_DELETE = 0x0B03;
    public static final int ROW_UPDATE = 0x0B05;
    public static final int ROW_OVERWRITE = 0x0B06;
    public static final int ROW_FORWARD = 0x0B08;
    public static final int ROW_MULTI_INSERT = 0x0B0B;
    public static final int ROW_MULTI_DELETE = 0x0B0C;
    public static final int ROW_SUPPLEMENTAL = 0x0B10;
    public static final int ROW_COMPRESSED = 0x0B16;

    public static final int LOB_INDEX = 0x1A02;
    public static final int DDL = 0x1801;

    public static final int LAYER_INDEX = 0x0A;
    public static final int LAYER_ROW = 0x0B;

    private OpCodes() {
    }

    public static int layer(int opCode) {
        return opCode >>> 8;
    }

    public static String toString(int opCode) {
        return (opCode >>> 8) + "." + (opCode & 0xFF);
    }
}
