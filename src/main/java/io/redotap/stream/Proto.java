package io.redotap.stream;

import io.redotap.common.RedoFormatException;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * 스트림 제어 메시지의 protobuf 인코딩. 요청은 읽기만, 응답은 쓰기만 한다.
 * 필드 번호와 코드 값은 받는 쪽 클라이언트의 정의와 같아야 한다.
 */
public final class Proto {

    public static final int REQUEST_INFO = 0;
    public static final int REQUEST_START = 1;
    public static final int REQUEST_CONTINUE = 2;
    public static final int REQUEST_CONFIRM = 3;

    public static final int RESPONSE_READY = 0;
    public static final int RESPONSE_FAILED_START = 1;
    public static final int RESPONSE_STARTING = 2;
    public static final int RESPONSE_ALREADY_STARTED = 3;
    public static final int RESPONSE_REPLICATE = 4;
    public static final int RESPONSE_PAYLOAD = 5;
    public static final int RESPONSE_INVALID_DATABASE = 6;
    public static final int RESPONSE_INVALID_COMMAND = 7;

    private static final int WIRE_VARINT = 0;
    private static final int WIRE_FIXED64 = 1;
    private static final int WIRE_BYTES = 2;
    private static final int WIRE_FIXED32 = 5;

    private static final int FIELD_CODE = 1;
    private static final int FIELD_DATABASE = 2;
    private static final int FIELD_SCN = 3;
    private static final int FIELD_C_SCN = 8;
    private static final int FIELD_C_IDX = 9;

    /** 요청 하나. 보내지 않은 필드는 NULL 이다. */
    public record Request(int code, String database, Long scn, Long cScn, Long cIdx) {
    }

    private Proto() {
    }

    /** 모르는 필드는 건너뛴다. */
    public static Request decodeRequest(byte[] data) throws RedoFormatException {
        int code = 0;
        String database = null;
        Long scn = null;
        Long cScn = null;
        Long cIdx = null;
        int[] at = {0};
        while (at[0] < data.length) {
            long key = varint(data, at);
            int field = (int) (key >>> 3);
            int wire = (int) (key & 7);
            switch (wire) {
                case WIRE_VARINT -> {
                    long value = varint(data, at);
                    switch (field) {
                        case FIELD_CODE -> code = (int) value;
                        case FIELD_SCN -> scn = value;
                        case FIELD_C_SCN -> cScn = value;
                        case FIELD_C_IDX -> cIdx = value;
                        default -> {
                        }
                    }
                }
                case WIRE_BYTES -> {
                    long length = varint(data, at);
                    if (length < 0 || length > data.length - at[0]) {
                        throw new RedoFormatException("request field " + field + " runs past the message");
                    }
                    if (field == FIELD_DATABASE) {
                        database = new String(data, at[0], (int) length, StandardCharsets.UTF_8);
                    }
                    at[0] += (int) length;
                }
                case WIRE_FIXED64 -> at[0] += 8;
                case WIRE_FIXED32 -> at[0] += 4;
                default -> throw new RedoFormatException("request has unsupported wire type " + wire);
            }
            if (at[0] > data.length) {
                throw new RedoFormatException("request field " + field + " runs past the message");
            }
        }
        return new Request(code, database, scn, cScn, cIdx);
    }

    /** 응답 코드만 담은 응답. 값이 0 인 코드는 필드를 쓰지 않으므로 빈 메시지다. */
    public static byte[] encodeResponse(int code) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (code != 0) {
            writeVarint(out, ((long) FIELD_CODE << 3) | WIRE_VARINT);
            writeVarint(out, code);
        }
        return out.toByteArray();
    }

    private static long varint(byte[] data, int[] at) throws RedoFormatException {
        long value = 0;
        for (int shift = 0; shift < 64; shift += 7) {
            if (at[0] >= data.length) {
                throw new RedoFormatException("request ends inside a number");
            }
            int b = data[at[0]++] & 0xFF;
            value |= (long) (b & 0x7F) << shift;
            if ((b & 0x80) == 0) {
                return value;
            }
        }
        throw new RedoFormatException("request has a number longer than 10 bytes");
    }

    private static void writeVarint(ByteArrayOutputStream out, long value) {
        while ((value & ~0x7FL) != 0) {
            out.write((int) ((value & 0x7F) | 0x80));
            value >>>= 7;
        }
        out.write((int) value);
    }
}
