package io.redotap.output;

import io.redotap.txn.Transaction;
import java.util.ArrayList;
import java.util.List;

/**
 * 트랜잭션 하나를 스트림 메시지들로 바꾸고 위치를 매긴다. 위치의 순번은 같은 커밋 SCN 안에서 이어진다.
 * 같은 redo 를 같은 사전으로 다시 읽으면 같은 위치가 나와야 한다. 재접속 때 그 위치로 이미 보낸 것을 가린다.
 */
public final class MessageBuilder {

    /** 메시지 하나와 그 위치. */
    public record Message(long cScn, long cIdx, String json) {
    }

    private final EventJson json;
    private long scn = -1;
    private long nextIdx;

    public MessageBuilder(EventJson json) {
        this.json = json;
    }

    /**
     * begin, 행 변경들, commit 순서의 메시지. 사전 테이블의 행은 뺀다. 남는 행 변경이 없으면 빈 목록이고 위치도 쓰지 않는다.
     *
     * @param timeNanos 커밋 시각, epoch 나노초
     */
    public List<Message> build(Transaction tx, List<RowChange> changes, long timeNanos) {
        List<RowChange> rows = new ArrayList<>(changes);
        rows.removeIf(row -> DictionaryTracker.isSystemTable(row.table()));
        if (rows.isEmpty()) {
            return List.of();
        }
        if (scn != tx.commitScn()) {
            scn = tx.commitScn();
            nextIdx = 0;
        }
        List<Message> out = new ArrayList<>(rows.size() + 2);
        out.add(new Message(scn, nextIdx, json.begin(head(tx, timeNanos))));
        long num = 0;
        for (RowChange row : rows) {
            out.add(new Message(scn, nextIdx, json.row(head(tx, timeNanos), row, num++)));
        }
        out.add(new Message(scn, nextIdx, json.commit(head(tx, timeNanos))));
        return out;
    }

    private EventJson.Head head(Transaction tx, long timeNanos) {
        return new EventJson.Head(scn, timeNanos, tx.xid(), scn, nextIdx++);
    }
}
