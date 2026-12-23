package io.redotap.output;

import io.redotap.common.RedoFormatException;
import io.redotap.common.Xid;
import io.redotap.txn.TxDdl;
import io.redotap.dict.SysCol;

/**
 * 스트림으로 보내는 메시지의 JSON 본문을 만든다. 메시지 하나에 연산 하나가 들어간다.
 * 필드 이름은 받는 쪽 클라이언트가 읽는 이름이다.
 */
public final class EventJson {

    /**
     * 메시지의 머리.
     *
     * @param scn 커밋 SCN
     * @param timeNanos 커밋 시각, epoch 나노초
     * @param cScn 메시지 위치의 SCN
     * @param cIdx 같은 cScn 안의 순번
     */
    public record Head(long scn, long timeNanos, Xid xid, long cScn, long cIdx) {
    }

    private final String database;
    private final ValueDecoder decoder;

    /** 풀지 못해 뺀 값. */
    public long valuesFailed;
    /** 다루지 않는 타입이라 뺀 값. */
    public long valuesUnsupported;

    public EventJson(String database, ValueDecoder decoder) {
        this.database = database;
        this.decoder = decoder;
    }

    public String begin(Head head) {
        return open(head).append("{\"op\":\"begin\"}]}").toString();
    }

    public String commit(Head head) {
        return open(head).append("{\"op\":\"commit\"}]}").toString();
    }

    /** num 은 트랜잭션 안에서 이 행 변경의 순번. */
    public String row(Head head, RowChange row, long num) {
        StringBuilder out = open(head);
        String op = switch (row.kind()) {
            case INSERT -> "c";
            case UPDATE -> "u";
            case DELETE -> "d";
        };
        out.append("{\"op\":\"").append(op).append("\",\"schema\":{\"owner\":").append(ValueDecoder.quote(row.table().owner()))
                .append(",\"table\":").append(ValueDecoder.quote(row.table().name())).append(",\"obj\":").append(row.obj())
                .append("},\"num\":").append(num).append(",\"rid\":\"")
                .append(DictionaryTracker.rowId(row.dataObj(), row.bdba(), row.slot())).append('"');
        if (row.kind() != RowChange.Kind.INSERT) {
            out.append(",\"before\":");
            values(out, row, row.before());
        }
        if (row.kind() != RowChange.Kind.DELETE) {
            out.append(",\"after\":");
            values(out, row, row.after());
        }
        return out.append("}]}").toString();
    }

    /** DDL 문장 하나. num 은 트랜잭션 안에서의 순번. */
    public String ddl(Head head, TxDdl ddl, long num) {
        return open(head).append("{\"op\":\"ddl\",\"schema\":{\"owner\":").append(ValueDecoder.quote(text(ddl.owner())))
                .append(",\"table\":").append(ValueDecoder.quote(text(ddl.name()))).append(",\"obj\":").append(ddl.obj())
                .append("},\"num\":").append(num).append(",\"sql\":").append(ValueDecoder.quote(text(ddl.sql())))
                .append("}]}").toString();
    }

    /** DB 문자셋의 바이트를 글로. */
    public String text(byte[] bytes) {
        return new String(bytes, decoder.databaseCharset());
    }

    private StringBuilder open(Head head) {
        Xid xid = head.xid();
        return new StringBuilder(256).append("{\"scn\":").append(head.scn()).append(",\"tm\":").append(head.timeNanos())
                .append(",\"xid\":\"").append(String.format("0x%04x.%03x.%08x", xid.usn(), xid.slot(), xid.sqn()))
                .append("\",\"db\":").append(ValueDecoder.quote(database)).append(",\"c_scn\":").append(head.cScn())
                .append(",\"c_idx\":").append(head.cIdx()).append(",\"payload\":[");
    }

    /** redo 에 없는 컬럼은 넣지 않는다. 시스템이 만든 컬럼과 사용 안 함 컬럼도 넣지 않는다. 사용자가 숨긴 컬럼은 넣는다. */
    private void values(StringBuilder out, RowChange row, byte[][] values) {
        out.append('{');
        boolean first = true;
        for (SysCol column : row.table().columns()) {
            byte[] value = column.segCol() <= values.length ? values[column.segCol() - 1] : null;
            if (value == null || column.isSystemGenerated() || column.isUnused()) {
                continue;
            }
            String text;
            if (value.length == 0) {
                text = "null";
            } else if (!ValueDecoder.supports(column.type())) {
                valuesUnsupported++;
                continue;
            } else {
                try {
                    text = decoder.json(column, value);
                } catch (RedoFormatException e) {
                    valuesFailed++;
                    continue;
                }
            }
            if (!first) {
                out.append(',');
            }
            first = false;
            out.append(ValueDecoder.quote(column.name())).append(':').append(text);
        }
        out.append('}');
    }
}
