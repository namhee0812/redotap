package io.redotap.txn;

import io.redotap.common.Xid;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** 조립 중이거나 끝난 트랜잭션 하나. */
public final class Transaction {

    private final Xid xid;
    private final int conId;
    private final long beginScn;
    private final List<TxOp> ops = new ArrayList<>();
    private final List<TxDdl> ddls = new ArrayList<>();
    private long commitScn;
    private boolean rolledBack;
    private PendingDdl pendingDdl;

    /** 여러 벡터로 나뉘어 오는 DDL 문장. 조각을 다 받을 때까지 모은다. */
    static final class PendingDdl {
        final int type;
        final byte[] owner;
        final byte[] name;
        final long obj;
        final int count;
        final ByteArrayOutputStream sql = new ByteArrayOutputStream();
        int received = 1;

        PendingDdl(int type, byte[] owner, byte[] name, long obj, int count, byte[] first) {
            this.type = type;
            this.owner = owner;
            this.name = name;
            this.obj = obj;
            this.count = count;
            sql.writeBytes(first);
        }
    }

    Transaction(Xid xid, int conId, long beginScn) {
        this.xid = xid;
        this.conId = conId;
        this.beginScn = beginScn;
    }

    public Xid xid() {
        return xid;
    }

    public int conId() {
        return conId;
    }

    /** 시작 레코드의 SCN. */
    public long beginScn() {
        return beginScn;
    }

    /** 끝 레코드의 SCN. 끝나기 전에는 0. */
    public long commitScn() {
        return commitScn;
    }

    /** 롤백으로 끝났는지. 그러면 연산을 내보내지 않는다. */
    public boolean rolledBack() {
        return rolledBack;
    }

    /** 남아 있는 연산. 부분 롤백으로 되돌려진 것은 빠져 있다. */
    public List<TxOp> ops() {
        return Collections.unmodifiableList(ops);
    }

    /** 이 트랜잭션에서 실행된 DDL 문장. 실행 순서다. */
    public List<TxDdl> ddls() {
        return Collections.unmodifiableList(ddls);
    }

    void add(TxDdl ddl) {
        ddls.add(ddl);
    }

    PendingDdl pendingDdl() {
        return pendingDdl;
    }

    void pendingDdl(PendingDdl pending) {
        this.pendingDdl = pending;
    }

    void add(TxOp op) {
        ops.add(op);
    }

    TxOp lastOp() {
        return ops.isEmpty() ? null : ops.get(ops.size() - 1);
    }

    void removeLastOp() {
        ops.remove(ops.size() - 1);
    }

    void end(long scn, boolean rollback) {
        this.commitScn = scn;
        this.rolledBack = rollback;
    }
}
