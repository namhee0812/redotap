package io.redotap.output;

import io.redotap.common.RedoFormatException;
import io.redotap.dict.SysCol;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;

/** 행에 저장된 바이트를 타입에 맞는 글로 푼다. NULL(길이 0)은 호출하는 쪽에서 가린다. */
public final class ValueDecoder {

    /** 이름을 모르는 지역 번호의 시간대를 UTC 로 낸 횟수. */
    public long regionZonesAsUtc;

    private static final Map<Integer, String> REGIONS = loadRegions();

    public static final int TYPE_VARCHAR2 = 1;
    public static final int TYPE_NUMBER = 2;
    public static final int TYPE_DATE = 12;
    public static final int TYPE_RAW = 23;
    public static final int TYPE_CHAR = 96;
    public static final int TYPE_BINARY_FLOAT = 100;
    public static final int TYPE_BINARY_DOUBLE = 101;
    public static final int TYPE_TIMESTAMP = 180;
    public static final int TYPE_TIMESTAMP_TZ = 181;
    public static final int TYPE_INTERVAL_YM = 182;
    public static final int TYPE_INTERVAL_DS = 183;
    public static final int TYPE_TIMESTAMP_LTZ = 231;

    private static final int CHARSET_FORM_NATIONAL = 2;
    private static final Map<String, String> JAVA_CHARSETS = Map.of("AL32UTF8", "UTF-8", "UTF8", "UTF-8",
            "AL16UTF16", "UTF-16BE", "KO16MSWIN949", "x-windows-949", "KO16KSC5601", "EUC-KR", "US7ASCII", "US-ASCII",
            "WE8ISO8859P1", "ISO-8859-1", "WE8MSWIN1252", "windows-1252");

    private final Charset database;
    private final Charset national;

    /** Oracle 문자셋 이름을 받는다. 모르는 이름이면 예외. */
    public ValueDecoder(String databaseCharset, String nationalCharset) throws RedoFormatException {
        this.database = javaCharset(databaseCharset);
        this.national = javaCharset(nationalCharset);
    }

    private static Charset javaCharset(String oracleName) throws RedoFormatException {
        String name = JAVA_CHARSETS.get(oracleName);
        if (name == null || !Charset.isSupported(name)) {
            throw new RedoFormatException("unsupported database character set: " + oracleName);
        }
        return Charset.forName(name);
    }

    /** 풀 수 있는 타입인지. 아니면 decode 는 16진수를 돌려준다. */
    public static boolean supports(int type) {
        return switch (type) {
            case TYPE_VARCHAR2, TYPE_NUMBER, TYPE_DATE, TYPE_RAW, TYPE_CHAR, TYPE_BINARY_FLOAT, TYPE_BINARY_DOUBLE,
                    TYPE_TIMESTAMP, TYPE_TIMESTAMP_TZ, TYPE_INTERVAL_YM, TYPE_INTERVAL_DS, TYPE_TIMESTAMP_LTZ -> true;
            default -> false;
        };
    }

    /** value 는 길이 1 이상이다. 형식이 타입과 맞지 않으면 예외. */
    public String decode(SysCol column, byte[] value) throws RedoFormatException {
        return switch (column.type()) {
            case TYPE_VARCHAR2, TYPE_CHAR -> text(value, column.charsetForm() == CHARSET_FORM_NATIONAL ? national : database);
            case TYPE_NUMBER -> number(value);
            case TYPE_DATE -> dateTime(value, 7, column);
            case TYPE_TIMESTAMP, TYPE_TIMESTAMP_LTZ -> dateTime(value, value.length == 7 ? 7 : 11, column);
            case TYPE_TIMESTAMP_TZ -> dateTime(value, 13, column);
            case TYPE_BINARY_FLOAT -> Float.toString(Float.intBitsToFloat((int) binary(value, 4, column)));
            case TYPE_BINARY_DOUBLE -> Double.toString(Double.longBitsToDouble(binary(value, 8, column)));
            case TYPE_INTERVAL_YM -> intervalYm(value, column);
            case TYPE_INTERVAL_DS -> intervalDs(value, column);
            default -> HexFormat.of().formatHex(value);
        };
    }

    private static String text(byte[] value, Charset charset) throws RedoFormatException {
        try {
            return charset.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(value)).toString();
        } catch (CharacterCodingException e) {
            throw new RedoFormatException("bytes are not valid " + charset.name() + ": "
                    + HexFormat.of().formatHex(value, 0, Math.min(value.length, 32)));
        }
    }

    /** 지수 1바이트와 100진수 자릿값들. 음수는 값을 뒤집어 저장하고 끝에 0x66 이 붙을 수 있다. */
    public static String number(byte[] v) throws RedoFormatException {
        int first = v[0] & 0xFF;
        if (v.length == 1) {
            if (first == 0x80) {
                return "0";
            }
            if (first == 0x00) {
                return "-Infinity";
            }
            throw new RedoFormatException("invalid NUMBER: " + HexFormat.of().formatHex(v));
        }
        if (v.length == 2 && first == 0xFF && (v[1] & 0xFF) == 0x65) {
            return "Infinity";
        }
        boolean positive = (first & 0x80) != 0;
        int end = v.length;
        if (!positive && (v[end - 1] & 0xFF) == 0x66) {
            end--;
        }
        int exponent = positive ? first - 0xC1 : 0x3E - first;
        StringBuilder digits = new StringBuilder();
        for (int i = 1; i < end; i++) {
            int d = positive ? (v[i] & 0xFF) - 1 : 0x65 - (v[i] & 0xFF);
            if (d < 0 || d > 99) {
                throw new RedoFormatException("invalid NUMBER: " + HexFormat.of().formatHex(v));
            }
            digits.append((char) ('0' + d / 10)).append((char) ('0' + d % 10));
        }
        if (digits.length() == 0) {
            throw new RedoFormatException("invalid NUMBER: " + HexFormat.of().formatHex(v));
        }
        int scale = 2 * ((end - 1) - (exponent + 1));
        BigDecimal n = new BigDecimal(new BigInteger(digits.toString()), scale);
        if (!positive) {
            n = n.negate();
        }
        return n.signum() == 0 ? "0" : n.stripTrailingZeros().toPlainString();
    }

    /** 세기와 연도는 100 을, 시분초는 1 을 더해 저장한다. 8~11 은 나노초, 12~13 은 시간대다. */
    private static String dateTime(byte[] v, int length, SysCol column) throws RedoFormatException {
        if (v.length != length) {
            throw new RedoFormatException("column " + column.name() + " of type " + column.type() + " has " + v.length
                    + " bytes, expected " + length);
        }
        int year = ((v[0] & 0xFF) - 100) * 100 + ((v[1] & 0xFF) - 100);
        StringBuilder out = new StringBuilder();
        out.append(year < 0 ? "-" : "").append(String.format("%04d-%02d-%02d %02d:%02d:%02d", Math.abs(year),
                v[2] & 0xFF, v[3] & 0xFF, (v[4] & 0xFF) - 1, (v[5] & 0xFF) - 1, (v[6] & 0xFF) - 1));
        if (column.type() == TYPE_DATE) {
            return out.toString();
        }
        long nanos = length >= 11 ? ByteBuffer.wrap(v, 7, 4).getInt() & 0xFFFF_FFFFL : 0;
        out.append(String.format(".%09d", nanos));
        if (length == 13) {
            // 시각은 UTC 로 저장된다. 시간대는 오프셋이거나 지역 번호다.
            int h = v[11] & 0xFF;
            int m = v[12] & 0xFF;
            if ((h & 0x80) != 0) {
                out.append(" UTC region=").append(((h & 0x7F) << 6) | ((m & 0xFC) >> 2));
            } else {
                out.append(String.format(" UTC offset=%+03d:%02d", h - 20, Math.abs(m - 60)));
            }
        }
        return out.toString();
    }

    /** 부호 비트를 뒤집어 저장하고 음수는 전체를 뒤집는다. */
    private static long binary(byte[] v, int length, SysCol column) throws RedoFormatException {
        if (v.length != length) {
            throw new RedoFormatException("column " + column.name() + " has " + v.length + " bytes, expected " + length);
        }
        long bits = 0;
        for (byte b : v) {
            bits = (bits << 8) | (b & 0xFF);
        }
        long top = 1L << (length * 8 - 1);
        long mask = length == 8 ? -1L : (1L << (length * 8)) - 1;
        return (bits & top) != 0 ? bits ^ top : ~bits & mask;
    }

    private static String intervalYm(byte[] v, SysCol column) throws RedoFormatException {
        if (v.length != 5) {
            throw new RedoFormatException("column " + column.name() + " has " + v.length + " bytes, expected 5");
        }
        long years = (ByteBuffer.wrap(v, 0, 4).getInt() & 0xFFFF_FFFFL) - 0x8000_0000L;
        int months = (v[4] & 0xFF) - 60;
        return (years < 0 || months < 0 ? "-" : "+") + Math.abs(years) + "-" + String.format("%02d", Math.abs(months));
    }

    private static String intervalDs(byte[] v, SysCol column) throws RedoFormatException {
        if (v.length != 11) {
            throw new RedoFormatException("column " + column.name() + " has " + v.length + " bytes, expected 11");
        }
        long days = (ByteBuffer.wrap(v, 0, 4).getInt() & 0xFFFF_FFFFL) - 0x8000_0000L;
        int h = (v[4] & 0xFF) - 60;
        int m = (v[5] & 0xFF) - 60;
        int s = (v[6] & 0xFF) - 60;
        long nanos = (ByteBuffer.wrap(v, 7, 4).getInt() & 0xFFFF_FFFFL) - 0x8000_0000L;
        boolean negative = days < 0 || h < 0 || m < 0 || s < 0 || nanos < 0;
        return (negative ? "-" : "+") + Math.abs(days) + String.format(" %02d:%02d:%02d.%09d", Math.abs(h), Math.abs(m),
                Math.abs(s), Math.abs(nanos));
    }

    /**
     * 값을 JSON 표기로 바꾼다. 숫자는 JSON 숫자, 날짜와 시각은 UTC 기준 epoch 나노초,
     * 시간대가 있는 시각은 "나노초,시간대" 문자열, RAW 는 16진수 문자열이다.
     */
    public String json(SysCol column, byte[] value) throws RedoFormatException {
        return switch (column.type()) {
            case TYPE_VARCHAR2, TYPE_CHAR -> quote(text(value, column.charsetForm() == CHARSET_FORM_NATIONAL ? national : database));
            case TYPE_NUMBER -> numberOrText(number(value));
            case TYPE_DATE -> epochNanos(value, 7, column).toString();
            case TYPE_TIMESTAMP, TYPE_TIMESTAMP_LTZ -> epochNanos(value, value.length == 7 ? 7 : 11, column).toString();
            case TYPE_TIMESTAMP_TZ -> quote(epochNanos(value, 13, column) + "," + zone(value));
            case TYPE_RAW -> quote(HexFormat.of().formatHex(value));
            case TYPE_BINARY_FLOAT -> numberOrText(Float.toString(Float.intBitsToFloat((int) binary(value, 4, column))));
            case TYPE_BINARY_DOUBLE -> numberOrText(Double.toString(Double.longBitsToDouble(binary(value, 8, column))));
            case TYPE_INTERVAL_YM -> quote(intervalYm(value, column));
            case TYPE_INTERVAL_DS -> quote(intervalDs(value, column).replace(' ', ','));
            default -> throw new RedoFormatException("unsupported column type " + column.type() + ": " + column.name());
        };
    }

    /** 무한대와 NaN 은 JSON 숫자가 아니라서 문자열로 낸다. */
    private static String numberOrText(String n) {
        return n.endsWith("Infinity") || n.equals("NaN") ? quote(n) : n;
    }

    /** 저장된 연월일시분초를 UTC 로 보고 센다. 기원전은 저장된 연도에 1 을 더해야 천문학적 연도다. */
    private static BigInteger epochNanos(byte[] v, int length, SysCol column) throws RedoFormatException {
        if (v.length != length) {
            throw new RedoFormatException("column " + column.name() + " of type " + column.type() + " has " + v.length
                    + " bytes, expected " + length);
        }
        int year = ((v[0] & 0xFF) - 100) * 100 + ((v[1] & 0xFF) - 100);
        long seconds;
        try {
            seconds = LocalDateTime.of(year < 0 ? year + 1 : year, v[2] & 0xFF, v[3] & 0xFF, (v[4] & 0xFF) - 1,
                    (v[5] & 0xFF) - 1, (v[6] & 0xFF) - 1).toEpochSecond(ZoneOffset.UTC);
        } catch (DateTimeException e) {
            throw new RedoFormatException("column " + column.name() + " has an invalid date: " + HexFormat.of().formatHex(v));
        }
        long nanos = length >= 11 ? ByteBuffer.wrap(v, 7, 4).getInt() & 0xFFFF_FFFFL : 0;
        return BigInteger.valueOf(seconds).multiply(BigInteger.valueOf(1_000_000_000L)).add(BigInteger.valueOf(nanos));
    }

    /** 오프셋은 "+09:00" 모양, 지역은 "Asia/Seoul" 같은 이름이다. 표에 없는 지역 번호는 UTC 로 내고 센다. */
    private String zone(byte[] v) {
        int h = v[11] & 0xFF;
        int m = v[12] & 0xFF;
        if ((h & 0x80) != 0) {
            String name = REGIONS.get((h & 0x7F) << 6 | m >> 2);
            if (name != null) {
                return name;
            }
            regionZonesAsUtc++;
            return "+00:00";
        }
        boolean negative = h - 20 < 0 || m - 60 < 0;
        return String.format("%s%02d:%02d", negative ? "-" : "+", Math.abs(h - 20), Math.abs(m - 60));
    }

    /** 지역 번호와 이름의 표를 읽는다. 한 줄에 번호와 이름이 빈칸으로 나뉘어 있다. */
    private static Map<Integer, String> loadRegions() {
        Map<Integer, String> regions = new HashMap<>();
        try (InputStream in = ValueDecoder.class.getResourceAsStream("tzregions.txt")) {
            if (in == null) {
                throw new IllegalStateException("tzregions.txt is missing");
            }
            for (String line : new String(in.readAllBytes(), StandardCharsets.US_ASCII).split("\n")) {
                int blank = line.indexOf(' ');
                if (blank > 0) {
                    regions.put(Integer.parseInt(line.substring(0, blank)), line.substring(blank + 1).trim());
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return regions;
    }

    /** JSON 문자열로 감싼다. */
    public static String quote(String text) {
        StringBuilder out = new StringBuilder(text.length() + 2).append('"');
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        return out.append('"').toString();
    }

    /** DB 문자셋. */
    public Charset databaseCharset() {
        return database;
    }

    /** 문자 타입이 쓰는 문자셋 이름. 진단 출력용. */
    public String charsetName(SysCol column) {
        return (column.charsetForm() == CHARSET_FORM_NATIONAL ? national : database).name();
    }
}
