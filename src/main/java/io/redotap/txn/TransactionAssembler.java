package io.redotap.txn;

import io.redotap.common.RedoFormatException;
import io.redotap.common.Scn;
import io.redotap.common.Xid;
import io.redotap.parser.ChangeVector;
import io.redotap.parser.OpCodes;
import io.redotap.parser.RedoRecord;
import io.redotap.parser.TxVectors;
import io.redotap.parser.TxVectors.UndoHead;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * 처리 순서로 들어오는 레코드에서 트랜잭션을 조립한다.
 * 시작 레코드를 본 트랜잭션만 다루고, 끝 레코드를 만나면 넘겨준다.
 */
public final class TransactionAssembler {

    private final int majorVersion;
    private final Consumer<Transaction> onEnd;
    private static final int DDL_FIELD_HEAD = 1;
    private static final int DDL_FIELD_SQL = 8;
    private static final int DDL_FIELD_OWNER = 9;
    private static final int DDL_FIELD_NAME = 10;
    private static final int DDL_FIELD_OBJ = 12;
    private static final int DDL_HEAD_LENGTH = 22;
    private static final int DDL_HEAD_USN = 4;
    private static final int DDL_HEAD_SLOT = 6;
    private static final int DDL_HEAD_SQN = 8;
    private static final int DDL_HEAD_TYPE = 12;
    private static final int DDL_FIELD_PIECE = 2;
    private static final int DDL_HEAD_KIND = 16;
    private static final int DDL_KIND_STATEMENT = 0;
    private static final int DDL_KIND_CONTINUED = 1;
    private static final int DDL_HEAD_SEQ = 18;
    private static final int DDL_HEAD_COUNT = 20;

    private final Map<Long, Transaction> open = new HashMap<>();
    private final Set<Long> rollbackWithoutTransactionSeen = new HashSet<>();
    private final AssemblerStats stats = new AssemblerStats();

    /**
     * @param majorVersion redo 의 메이저 버전
     * @param onEnd 끝난 트랜잭션을 받는 쪽. 롤백으로 끝난 것도 받는다
     */
    public TransactionAssembler(int majorVersion, Consumer<Transaction> onEnd) {
        this.majorVersion = majorVersion;
        this.onEnd = onEnd;
    }

    /** 열려 있는 트랜잭션 중 가장 이른 시작 SCN. 열린 것이 없으면 {@link Scn#NONE}. */
    public long oldestOpenBeginScn() {
        long oldest = Scn.NONE;
        for (Transaction tx : open.values()) {
            if (oldest == Scn.NONE || tx.beginScn() < oldest) {
                oldest = tx.beginScn();
            }
        }
        return oldest;
    }

    public AssemblerStats stats() {
        stats.open = open.size();
        return stats;
    }

    /** 레코드 하나를 처리한다. 레코드는 처리 순서로 들어와야 한다. */
    public void add(RedoRecord record) throws RedoFormatException {
        List<ChangeVector> vectors = ChangeVector.parseAll(record, majorVersion);
        ChangeVector prev = null;
        for (ChangeVector cur : vectors) {
            if (cur.encrypted()) {
                stats.encryptedVectors++;
                prev = null;
                continue;
            }
            int op = cur.opCode();
            if (prev != null) {
                if (prev.opCode() == OpCodes.UNDO) {
                    if (op == OpCodes.UNDO) {
                        addSingle(prev);
                        prev = cur;
                        continue;
                    }
                    if (isControl(op)) {
                        // undo 의 짝이 아니다. 삼키면 트랜잭션의 시작이나 끝을 놓치므로 아래에서 따로 처리한다.
                        stats.undoBeforeControl++;
                        prev = null;
                    } else {
                        if (OpCodes.layer(op) == OpCodes.LAYER_INDEX || op == OpCodes.LOB_INDEX) {
                            stats.indexPairs++;
                        } else if (OpCodes.layer(op) == OpCodes.LAYER_ROW || op == OpCodes.SESSION_INFO || op == OpCodes.SESSION_INFO_2) {
                            addPair(prev, cur);
                        } else if (TxVectors.undoHead(prev).undoFor() == TxVectors.UNDO_FOR_ROW) {
                            stats.unknownUndoPair++;
                        }
                        prev = null;
                        continue;
                    }
                }
            }
            if (prev != null) {
                if (op == OpCodes.ROLLBACK_UNDO || op == OpCodes.ROLLBACK_UNDO_2) {
                    if (OpCodes.layer(prev.opCode()) == OpCodes.LAYER_ROW) {
                        rollbackPair(prev, cur);
                    } else if (TxVectors.rollbackHead(cur).undoFor() == TxVectors.UNDO_FOR_ROW) {
                        stats.unknownRollbackPair++;
                    }
                    prev = null;
                    continue;
                }
            }
            if (op == OpCodes.UNDO) {
                int flags = TxVectors.undoHead(cur).flags();
                if ((flags & (TxVectors.UNDO_FLAG_MULTI_TAIL | TxVectors.UNDO_FLAG_MULTI_MID)) != 0) {
                    addSingle(cur);
                    prev = null;
                    continue;
                }
            } else if (op == OpCodes.ROLLBACK_UNDO || op == OpCodes.ROLLBACK_UNDO_2) {
                rollbackSingle(cur);
                prev = null;
                continue;
            } else if (op == OpCodes.BEGIN) {
                begin(cur);
                prev = null;
                continue;
            } else if (op == OpCodes.COMMIT) {
                end(cur);
                prev = null;
                continue;
            } else if (op == OpCodes.DDL) {
                ddl(cur);
                prev = null;
                continue;
            }
            prev = cur;
        }
        if (prev != null && prev.opCode() == OpCodes.UNDO) {
            addSingle(prev);
        }
    }

    /** 트랜잭션의 시작, 끝, 롤백, DDL 처럼 혼자 처리되는 벡터인지. */
    private static boolean isControl(int op) {
        return op == OpCodes.BEGIN || op == OpCodes.COMMIT || op == OpCodes.ROLLBACK_UNDO || op == OpCodes.ROLLBACK_UNDO_2
                || op == OpCodes.DDL;
    }

    /**
     * 문장을 담은 벡터를 트랜잭션에 단다. 긴 문장은 여러 벡터로 나뉘어 온다. 첫 조각에 소유자와 이름이 있고
     * 나머지 조각에는 이어지는 글만 있다. 문장이 아닌 것(컬럼 정보만 담은 것 등)은 세기만 한다.
     */
    private void ddl(ChangeVector v) throws RedoFormatException {
        stats.ddlVectors++;
        if (v.fieldCount() < DDL_FIELD_PIECE || v.fieldLength(DDL_FIELD_HEAD) < DDL_HEAD_LENGTH) {
            return;
        }
        int kind = v.u16(DDL_FIELD_HEAD, DDL_HEAD_KIND);
        int seq = v.u16(DDL_FIELD_HEAD, DDL_HEAD_SEQ);
        int count = v.u16(DDL_FIELD_HEAD, DDL_HEAD_COUNT);
        boolean first = kind == DDL_KIND_STATEMENT && seq == 1 && count >= 1 && v.fieldCount() >= DDL_FIELD_OBJ
                && v.fieldLength(DDL_FIELD_SQL) >= 2 && v.fieldLength(DDL_FIELD_OWNER) > 0
                && v.fieldLength(DDL_FIELD_NAME) > 0;
        boolean next = kind == DDL_KIND_CONTINUED && seq > 1 && seq <= count;
        if (!first && !next) {
            return;
        }
        Xid xid = new Xid(v.u16(DDL_FIELD_HEAD, DDL_HEAD_USN), v.u16(DDL_FIELD_HEAD, DDL_HEAD_SLOT),
                v.u32(DDL_FIELD_HEAD, DDL_HEAD_SQN));
        Transaction tx = find(xid, v);
        if (tx == null) {
            if (first) {
                stats.ddlWithoutTransaction++;
            }
            return;
        }
        Transaction.PendingDdl pending = tx.pendingDdl();
        if (first) {
            if (pending != null) {
                stats.ddlIncomplete++;
            }
            pending = new Transaction.PendingDdl(v.u16(DDL_FIELD_HEAD, DDL_HEAD_TYPE),
                    v.bytes(DDL_FIELD_OWNER, 0, v.fieldLength(DDL_FIELD_OWNER)),
                    v.bytes(DDL_FIELD_NAME, 0, v.fieldLength(DDL_FIELD_NAME)),
                    v.fieldLength(DDL_FIELD_OBJ) >= 4 ? v.u32(DDL_FIELD_OBJ, 0) : 0, count,
                    v.bytes(DDL_FIELD_SQL, 0, v.fieldLength(DDL_FIELD_SQL)));
        } else {
            if (pending == null || pending.count != count || pending.received + 1 != seq) {
                // 첫 조각이 없거나 순서가 어긋났다. 모으던 것이 있으면 버린다.
                if (pending != null) {
                    stats.ddlIncomplete++;
                    tx.pendingDdl(null);
                }
                return;
            }
            pending.sql.writeBytes(v.bytes(DDL_FIELD_PIECE, 0, v.fieldLength(DDL_FIELD_PIECE)));
            pending.received = seq;
        }
        if (pending.received < pending.count) {
            tx.pendingDdl(pending);
            return;
        }
        tx.pendingDdl(null);
        byte[] sql = pending.sql.toByteArray();
        // 문장은 0 으로 끝난다.
        int length = sql.length > 0 && sql[sql.length - 1] == 0 ? sql.length - 1 : sql.length;
        tx.add(new TxDdl(pending.type, pending.owner, pending.name, pending.obj, Arrays.copyOf(sql, length)));
        stats.ddlStatements++;
    }

    private static long key(int usn, int slot, int conId) {
        return ((long) conId << 32) | ((long) (usn & 0xFFFF) << 16) | (slot & 0xFFFF);
    }

    /** 순번까지 같은 열린 트랜잭션을 찾는다. 슬롯은 같은데 순번이 다르면 앞 트랜잭션의 끝을 놓친 것이다. */
    private Transaction find(Xid xid, ChangeVector at) throws RedoFormatException {
        Transaction tx = open.get(key(xid.usn(), xid.slot(), at.conId()));
        if (tx != null && !tx.xid().equals(xid)) {
            throw conflict(xid, tx, at);
        }
        return tx;
    }

    private static RedoFormatException conflict(Xid xid, Transaction tx, ChangeVector at) {
        RedoRecord r = at.record();
        return new RedoFormatException("block " + r.block() + " offset " + r.blockOffset() + ": transaction " + xid
                + " conflicts with open transaction " + tx.xid());
    }

    private void begin(ChangeVector v) throws RedoFormatException {
        Xid xid = TxVectors.beginXid(v);
        if (xid.sqn() == 0) {
            stats.beginSkipped++;
            return;
        }
        long key = key(xid.usn(), xid.slot(), v.conId());
        Transaction existing = open.get(key);
        if (existing != null) {
            throw conflict(xid, existing, v);
        }
        open.put(key, new Transaction(xid, v.conId(), v.record().scn()));
        stats.begun++;
    }

    private void end(ChangeVector v) throws RedoFormatException {
        Xid xid = TxVectors.commitXid(v);
        long key = key(xid.usn(), xid.slot(), v.conId());
        rollbackWithoutTransactionSeen.remove(key);
        Transaction tx = find(xid, v);
        if (tx == null) {
            stats.endWithoutTransaction++;
            return;
        }
        if (tx.pendingDdl() != null) {
            stats.ddlIncomplete++;
            tx.pendingDdl(null);
        }
        boolean rollback = TxVectors.commitIsRollback(v);
        tx.end(v.record().scn(), rollback);
        open.remove(key);
        if (rollback) {
            stats.rolledBack++;
        } else {
            stats.committed++;
        }
        onEnd.accept(tx);
    }

    private void addPair(ChangeVector undo, ChangeVector redo) throws RedoFormatException {
        Transaction tx = find(TxVectors.undoXid(undo), undo);
        if (tx == null) {
            stats.opsWithoutTransaction++;
            return;
        }
        UndoHead head = TxVectors.undoHead(undo);
        checkBlockAddress(TxVectors.undoBlockAddress(undo, head), redo);
        switch (redo.opCode()) {
            case OpCodes.SESSION_INFO, OpCodes.SESSION_INFO_2, OpCodes.ROW_INSERT, OpCodes.ROW_DELETE, OpCodes.ROW_UPDATE,
                    OpCodes.ROW_OVERWRITE, OpCodes.ROW_FORWARD, OpCodes.ROW_MULTI_INSERT, OpCodes.ROW_MULTI_DELETE,
                    OpCodes.ROW_SUPPLEMENTAL, OpCodes.ROW_COMPRESSED -> {
                tx.add(new TxOp(undo, redo, head.obj(), head.dataObj()));
                stats.opsAdded++;
            }
            default -> stats.opsSkipped++;
        }
    }

    private void addSingle(ChangeVector undo) throws RedoFormatException {
        Transaction tx = find(TxVectors.undoXid(undo), undo);
        if (tx == null) {
            stats.opsWithoutTransaction++;
            return;
        }
        UndoHead head = TxVectors.undoHead(undo);
        int undoFor = head.undoFor();
        if (undoFor != TxVectors.UNDO_FOR_UNDO && undoFor != TxVectors.UNDO_FOR_INDEX && undoFor != TxVectors.UNDO_FOR_ROW) {
            stats.opsSkipped++;
            return;
        }
        tx.add(new TxOp(undo, null, head.obj(), head.dataObj()));
        stats.opsAdded++;
    }

    /** 롤백 벡터에는 순번이 없어 undo 세그먼트 번호와 슬롯만으로 찾는다. */
    private Transaction findForRollback(ChangeVector undo, UndoHead head) {
        long key = key(undo.usn(), head.slot(), undo.conId());
        Transaction tx = open.get(key);
        if (tx == null) {
            if (rollbackWithoutTransactionSeen.add(key)) {
                stats.rollbackWithoutTransaction++;
            }
        }
        return tx;
    }

    private void rollbackPair(ChangeVector row, ChangeVector undo) throws RedoFormatException {
        if (!isReversal(row.opCode())) {
            // 행 잠금처럼 넣지 않는 연산을 되돌리는 벡터다. 넣은 적이 없으니 뺄 것도 없다.
            stats.rollbackIgnored++;
            return;
        }
        UndoHead head = TxVectors.rollbackHead(undo);
        Transaction tx = findForRollback(undo, head);
        if (tx == null) {
            return;
        }
        TxOp last = tx.lastOp();
        if (last == null) {
            stats.rollbackOnEmpty++;
            return;
        }
        if (!reverses(row.opCode(), last.redoOpCode()) || last.obj() != head.obj()) {
            mismatch(OpCodes.toString(row.opCode()), last, head);
            return;
        }
        tx.removeLastOp();
        stats.opsRolledBack++;
    }

    private void rollbackSingle(ChangeVector undo) throws RedoFormatException {
        UndoHead head = TxVectors.rollbackHead(undo);
        int undoFor = head.undoFor();
        if ((undoFor != TxVectors.UNDO_FOR_INDEX && undoFor != TxVectors.UNDO_FOR_ROW)
                || (head.flags() & TxVectors.UNDO_FLAG_USER_UNDO_DONE) == 0) {
            stats.rollbackIgnored++;
            return;
        }
        Transaction tx = findForRollback(undo, head);
        if (tx == null) {
            return;
        }
        TxOp last = tx.lastOp();
        if (last == null) {
            stats.rollbackOnEmpty++;
            return;
        }
        int lastOp = last.redoOpCode();
        boolean ok = lastOp == 0 || lastOp == OpCodes.ROW_SUPPLEMENTAL || lastOp == OpCodes.SESSION_INFO || lastOp == OpCodes.SESSION_INFO_2;
        if (!ok || last.obj() != head.obj()) {
            mismatch("single", last, head);
            return;
        }
        tx.removeLastOp();
        stats.opsRolledBack++;
    }

    /** 트랜잭션에 넣는 연산을 되돌릴 수 있는 행 연산인지. */
    private static boolean isReversal(int rollbackOp) {
        return switch (rollbackOp) {
            case OpCodes.ROW_INSERT, OpCodes.ROW_DELETE, OpCodes.ROW_UPDATE, OpCodes.ROW_OVERWRITE, OpCodes.ROW_FORWARD,
                    OpCodes.ROW_MULTI_INSERT, OpCodes.ROW_MULTI_DELETE, OpCodes.ROW_COMPRESSED -> true;
            default -> false;
        };
    }

    private void mismatch(String rollbackOp, TxOp last, UndoHead head) {
        stats.rollbackMismatch++;
        String kind = rollbackOp + " on " + OpCodes.toString(last.redoOpCode()) + (last.obj() != head.obj() ? " other-obj" : "");
        stats.rollbackMismatchKinds.merge(kind, 1L, Long::sum);
    }

    /** 롤백의 행 연산 rollbackOp 가 원래 연산 originalOp 를 되돌리는 짝인지. */
    private static boolean reverses(int rollbackOp, int originalOp) {
        return switch (originalOp) {
            case OpCodes.ROW_INSERT -> rollbackOp == OpCodes.ROW_DELETE;
            case OpCodes.ROW_DELETE -> rollbackOp == OpCodes.ROW_INSERT;
            case OpCodes.ROW_MULTI_INSERT -> rollbackOp == OpCodes.ROW_MULTI_DELETE;
            case OpCodes.ROW_MULTI_DELETE -> rollbackOp == OpCodes.ROW_MULTI_INSERT;
            case OpCodes.ROW_UPDATE, OpCodes.ROW_OVERWRITE, OpCodes.ROW_FORWARD, OpCodes.ROW_COMPRESSED -> rollbackOp == originalOp;
            default -> false;
        };
    }

    private void checkBlockAddress(long undoAddress, ChangeVector redo) {
        if (OpCodes.layer(redo.opCode()) != OpCodes.LAYER_ROW) {
            return;
        }
        long rowAddress = TxVectors.rowBlockAddress(redo);
        if (undoAddress != 0 && rowAddress != 0 && undoAddress != rowAddress) {
            stats.blockAddressMismatch++;
        }
    }
}
