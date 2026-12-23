package io.redotap.common;

import java.nio.ByteBuffer;

/** SCN 값 다루기. 부호 없는 값으로 long 에 담는다. 비교는 부호 없는 비교로 한다. */
public final class Scn {

    /** 아직 정해지지 않은 SCN. 온라인 로그의 끝 SCN 이 이 값이다. */
    public static final long NONE = 0xFFFF_FFFF_FFFFL;

    private Scn() {
    }

    /** 상위 16비트와 하위 32비트를 합친다. */
    public static long of(int high16, long low32) {
        return ((high16 & 0xFFFFL) << 32) | (low32 & 0xFFFF_FFFFL);
    }

    /**
     * 6바이트 또는 8바이트로 적힌 SCN 을 읽는다. buf 의 바이트 순서는 파일의 바이트 순서여야 한다.
     * 다섯째·여섯째 바이트의 최상위 비트가 켜져 있으면 8바이트 형식이다.
     */
    public static long read(ByteBuffer buf, int pos) {
        long low = buf.getInt(pos) & 0xFFFF_FFFFL;
        int mid = buf.getShort(pos + 4) & 0xFFFF;
        if (low == 0xFFFF_FFFFL && mid == 0xFFFF) {
            return NONE;
        }
        if ((mid & 0x8000) == 0) {
            return ((long) mid << 32) | low;
        }
        long next = buf.getShort(pos + 6) & 0xFFFFL;
        return ((long) (mid & 0x7FFF) << 48) | (next << 32) | low;
    }

    public static boolean isNone(long scn) {
        return scn == NONE;
    }

    public static String toString(long scn) {
        return isNone(scn) ? "none" : Long.toString(scn);
    }
}
