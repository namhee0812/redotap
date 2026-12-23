package io.redotap.output;

import io.redotap.common.RedoFormatException;
import io.redotap.dict.SysDictionary;
import io.redotap.dict.TableMap;
import io.redotap.txn.Transaction;
import java.nio.charset.Charset;
import java.util.Collection;
import java.util.List;

/**
 * 커밋된 트랜잭션을 행 변경으로 바꾸고, 그 트랜잭션에 든 사전 변경을 반영한다.
 * 사전 변경은 다음 트랜잭션부터 적용된다.
 */
public final class RowPipeline {

    private final SysDictionary dict;
    private final RowAssembler rows;
    private final DictionaryTracker tracker;
    private long rebuilds;

    /** charset 은 DB 문자셋, owners 는 대상 소유자. */
    public RowPipeline(SysDictionary dict, Charset charset, Collection<String> owners) {
        this.dict = dict;
        this.rows = new RowAssembler(tables());
        this.tracker = new DictionaryTracker(dict, charset, owners);
    }

    private TableMap tables() {
        return TableMap.build(dict, (owner, name) -> true);
    }

    /** 사전 테이블의 행도 들어 있다. 내보낼 때는 걸러야 한다. */
    public List<RowChange> process(Transaction tx) throws RedoFormatException {
        List<RowChange> changes = rows.assemble(tx);
        // 사전을 읽은 시점까지의 변경은 읽은 사전에 이미 들어 있다.
        if (tx.commitScn() > dict.scn() && tracker.apply(changes)) {
            rows.tables(tables());
            rebuilds++;
        }
        return changes;
    }

    public RowStats stats() {
        return rows.stats();
    }

    public DictionaryTracker tracker() {
        return tracker;
    }

    /** 사전이 바뀌어 테이블 표를 다시 만든 횟수. */
    public long rebuilds() {
        return rebuilds;
    }
}
