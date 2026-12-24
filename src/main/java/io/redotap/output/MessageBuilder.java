package io.redotap.output;

import io.redotap.common.RedoFormatException;
import io.redotap.txn.Transaction;
import io.redotap.txn.TxDdl;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.function.Consumer;

/**
 * 트랜잭션 하나를 스트림 메시지들로 바꾸고 위치를 매긴다. 위치의 순번은 같은 커밋 SCN 안에서 이어진다.
 * 같은 redo 를 같은 사전으로 다시 읽으면 같은 위치가 나와야 한다. 재접속 때 그 위치로 이미 보낸 것을 가린다.
 */
public final class MessageBuilder {

    /** 메시지 하나와 그 위치. */
    public record Message(long cScn, long cIdx, String json) {
    }

    private final EventJson json;
    private final TableFilter filter;
    private long scn = -1;
    private long nextIdx;

    /** owners 는 대상 소유자. 그 소유자의 객체에 대한 DDL 만 보낸다. */
    public MessageBuilder(EventJson json, Collection<String> owners) {
        this(json, TableFilter.ofOwners(owners));
    }

    /** filter 가 고른 테이블에 대한 DDL 만 보낸다. */
    public MessageBuilder(EventJson json, TableFilter filter) {
        this.json = json;
        this.filter = filter;
    }

    /** 한 트랜잭션의 행 변경을 하나씩 넘겨 주는 쪽. 사전 테이블의 행이 섞여 있어도 된다. */
    public interface Rows {
        void each(Consumer<RowChange> to) throws RedoFormatException;
    }

    /** 만든 메시지를 받는 쪽. */
    public interface Out {
        void send(Message message) throws IOException;
    }

    /** 내보낼 행 변경이 rowCount 개일 때 이 트랜잭션의 메시지 수. 보낼 것이 없으면 0. */
    public long size(Transaction tx, long rowCount) {
        long body = rowCount + ddls(tx).size();
        return body == 0 ? 0 : body + 2;
    }

    /** 이 트랜잭션의 첫 메시지가 받을 순번. */
    public long firstIdx(Transaction tx) {
        return scn == tx.commitScn() ? nextIdx : 0;
    }

    /** 보내지 않는 트랜잭션의 순번을 쓴다. 뒤에 같은 커밋 SCN 의 트랜잭션이 오면 순번이 이어져야 한다. */
    public void skip(Transaction tx, long messages) {
        nextIdx = firstIdx(tx) + messages;
        scn = tx.commitScn();
    }

    /**
     * begin, DDL 들, 행 변경들, commit 순서로 하나씩 만들어 넘긴다. 사전 테이블의 행은 뺀다.
     * 보낼 DDL 도 행 변경도 없으면 아무것도 넘기지 않고 위치도 쓰지 않는다.
     *
     * @param timeNanos 커밋 시각, epoch 나노초
     * @return 넘긴 메시지 수
     */
    public long send(Transaction tx, Rows rows, long timeNanos, Out out) throws RedoFormatException, IOException {
        nextIdx = firstIdx(tx);
        scn = tx.commitScn();
        long first = nextIdx;
        long[] num = {0};
        for (TxDdl ddl : ddls(tx)) {
            begin(tx, timeNanos, first, out);
            out.send(new Message(scn, nextIdx, json.ddl(head(tx, timeNanos), ddl, num[0]++)));
        }
        try {
            rows.each(row -> {
                if (DictionaryTracker.isSystemTable(row.table())) {
                    return;
                }
                try {
                    begin(tx, timeNanos, first, out);
                    out.send(new Message(scn, nextIdx, json.row(head(tx, timeNanos), row, num[0]++)));
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
        if (nextIdx != first) {
            out.send(new Message(scn, nextIdx, json.commit(head(tx, timeNanos))));
        }
        return nextIdx - first;
    }

    /** 이 트랜잭션에서 아직 아무것도 넘기지 않았으면 begin 을 넘긴다. */
    private void begin(Transaction tx, long timeNanos, long first, Out out) throws IOException {
        if (nextIdx == first) {
            out.send(new Message(scn, nextIdx, json.begin(head(tx, timeNanos))));
        }
    }

    private List<TxDdl> ddls(Transaction tx) {
        List<TxDdl> ddls = new ArrayList<>(tx.ddls());
        ddls.removeIf(ddl -> !filter.wants(json.text(ddl.owner()), json.text(ddl.name())));
        return ddls;
    }

    private EventJson.Head head(Transaction tx, long timeNanos) {
        return new EventJson.Head(scn, timeNanos, tx.xid(), scn, nextIdx++);
    }
}
