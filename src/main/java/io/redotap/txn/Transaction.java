package io.redotap.txn;

import io.redotap.common.Xid;
import io.redotap.parser.ChangeVector;
import io.redotap.parser.VectorCodec;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;

/** 조립 중이거나 끝난 트랜잭션 하나. */
public final class Transaction {

    private static final int SWAP_BUFFER = 1 << 16;
    /** 내린 연산을 되돌릴 때 한 번에 메모리로 올리는 분량. */
    private static final int SWAP_TAIL = 1 << 20;

    private final Xid xid;
    private final int conId;
    private final long beginScn;
    private final List<TxOp> ops = new ArrayList<>();
    private final List<TxDdl> ddls = new ArrayList<>();
    private long commitScn;
    private boolean rolledBack;
    private PendingDdl pendingDdl;
    /** 메모리에 있는 연산들의 크기(어림값). */
    private long memoryBytes;
    /** 파일로 내린 연산. 순서는 파일의 것이 먼저고 메모리의 것이 그 뒤다. */
    private Path swapFile;
    private long swappedOps;
    private long swapWritten;
    private long marks;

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

    /** 남아 있는 연산의 수. 부분 롤백으로 되돌려진 것은 빠져 있다. */
    public long opCount() {
        return swappedOps + ops.size();
    }

    /** 남아 있는 연산 전부를 목록으로. 파일로 내린 것까지 메모리에 올리므로 작은 트랜잭션에만 쓴다. */
    public List<TxOp> ops() {
        List<TxOp> all = new ArrayList<>();
        eachOp().forEach(all::add);
        return Collections.unmodifiableList(all);
    }

    /**
     * 남아 있는 연산을 순서대로 하나씩. 파일로 내린 것은 파일에서 읽어 넘기고 메모리에 모으지 않는다.
     * 파일을 읽지 못하면 {@link UncheckedIOException} 이다.
     */
    public Iterable<TxOp> eachOp() {
        if (swapFile == null) {
            return Collections.unmodifiableList(ops);
        }
        return () -> new Iterator<>() {
            private final DataInputStream in = open();
            private long left = swappedOps;
            private final Iterator<TxOp> tail = ops.iterator();

            @Override
            public boolean hasNext() {
                return left > 0 || tail.hasNext();
            }

            @Override
            public TxOp next() {
                if (left == 0) {
                    return tail.next();
                }
                try {
                    in.readInt();
                    TxOp op = readOp(in);
                    in.readInt();
                    if (--left == 0) {
                        in.close();
                    }
                    return op;
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
        };
    }

    private DataInputStream open() {
        try {
            return new DataInputStream(new BufferedInputStream(Files.newInputStream(swapFile), SWAP_BUFFER));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** 연산을 넣을 때 조립기가 그 객체에 대해 받은 표시들의 합. 부분 롤백으로 빠진 연산의 표시도 남아 있다. */
    public long marks() {
        return marks;
    }

    void mark(long bits) {
        marks |= bits;
    }

    /** 메모리에 있는 연산들의 크기(어림값). */
    public long memoryBytes() {
        return memoryBytes;
    }

    /** 파일에 쓴 바이트 수의 합. 내린 적이 없으면 0. */
    public long swapWritten() {
        return swapWritten;
    }

    /** 메모리의 연산을 전부 파일 끝에 붙이고 메모리에서 뺀다. */
    void swapOut(TxSwap swap) {
        if (ops.isEmpty()) {
            return;
        }
        if (swapFile == null) {
            swapFile = swap.newFile(xid);
        }
        try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(
                Files.newOutputStream(swapFile, StandardOpenOption.CREATE, StandardOpenOption.APPEND), SWAP_BUFFER))) {
            ByteArrayOutputStream one = new ByteArrayOutputStream();
            long written = 0;
            for (TxOp op : ops) {
                one.reset();
                DataOutputStream body = new DataOutputStream(one);
                body.writeLong(op.obj());
                body.writeLong(op.dataObj());
                VectorCodec.write(body, op.undo(), op.redo());
                // 길이를 앞뒤에 둔다. 뒤의 것은 끝에서부터 거꾸로 읽을 때 쓴다.
                out.writeInt(one.size());
                one.writeTo(out);
                out.writeInt(one.size());
                written += one.size() + 2L * Integer.BYTES;
            }
            swap.written(written);
            swapWritten += written;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        swappedOps += ops.size();
        ops.clear();
        memoryBytes = 0;
    }

    /** 파일 끝의 연산들을 메모리로 올리고 파일에서 잘라낸다. 부분 롤백이 내린 연산까지 되돌릴 때 쓴다. */
    private void swapInTail() {
        try (RandomAccessFile file = new RandomAccessFile(swapFile.toFile(), "rw")) {
            long end = file.length();
            long start = end;
            long count = 0;
            while (count < swappedOps && end - start < SWAP_TAIL) {
                file.seek(start - Integer.BYTES);
                start -= file.readInt() + 2L * Integer.BYTES;
                count++;
            }
            byte[] bytes = new byte[(int) (end - start)];
            file.seek(start);
            file.readFully(bytes);
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes));
            List<TxOp> loaded = new ArrayList<>();
            for (long i = 0; i < count; i++) {
                in.readInt();
                TxOp op = readOp(in);
                in.readInt();
                loaded.add(op);
                memoryBytes += cost(op);
            }
            ops.addAll(0, loaded);
            swappedOps -= count;
            file.setLength(start);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static TxOp readOp(DataInputStream in) throws IOException {
        long obj = in.readLong();
        long dataObj = in.readLong();
        ChangeVector[] pair = VectorCodec.read(in);
        return new TxOp(pair[0], pair[1], obj, dataObj);
    }

    private static long cost(TxOp op) {
        return VectorCodec.heapBytes(op.undo(), op.redo());
    }

    /** 내린 파일을 지운다. 이 트랜잭션을 다 쓴 뒤에 부른다. */
    public void discard() {
        if (swapFile != null) {
            try {
                Files.deleteIfExists(swapFile);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            swapFile = null;
            swappedOps = 0;
        }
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
        memoryBytes += cost(op);
    }

    TxOp lastOp() {
        if (ops.isEmpty() && swappedOps > 0) {
            swapInTail();
        }
        return ops.isEmpty() ? null : ops.get(ops.size() - 1);
    }

    /** {@link #lastOp} 이 돌려준 연산을 뺀다. */
    void removeLastOp() {
        memoryBytes -= cost(ops.remove(ops.size() - 1));
    }

    void end(long scn, boolean rollback) {
        this.commitScn = scn;
        this.rolledBack = rollback;
    }
}
