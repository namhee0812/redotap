package io.redotap.stream;

import io.redotap.common.RedoFormatException;
import io.redotap.common.Scn;
import io.redotap.output.MessageBuilder;
import io.redotap.output.MessageBuilder.Message;
import io.redotap.output.RowAssembler;
import io.redotap.txn.Transaction;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.sql.SQLException;
import java.util.function.LongSupplier;

/**
 * 그룹 하나에 보낼 메시지. 받는 쪽이 준 위치부터 따로 읽어 보내다가, 같이 읽는 쪽이 정해 준 자리에 닿으면
 * 그 뒤는 대기열에서 받아 보낸다. 대기열이 끊기면 마지막으로 보낸 위치부터 다시 따로 읽는다.
 */
public final class GroupSource implements MessageSource {

    private static final long ATTACH_RETRY_NANOS = 1_000_000_000L;

    private final String name;
    private final SharedReader shared;
    private final RedoLogSource own;
    private final PrintStream log;
    private SharedReader.Ticket ticket;
    private long nextAttach;

    /** own 은 이 그룹의 테이블만 읽는 쪽이고 체크포인트도 이 그룹의 것이다. */
    public GroupSource(String name, SharedReader shared, RedoLogSource own, PrintStream log) {
        this.name = name;
        this.shared = shared;
        this.own = own;
        this.log = log;
    }

    @Override
    public void run(Resume from, Sink sink) throws IOException, RedoFormatException, SQLException, InterruptedException {
        Message[] last = {null};
        Sink counting = new Sink() {
            @Override
            public void send(Message message) throws IOException {
                sink.send(message);
                last[0] = message;
            }

            @Override
            public void restartPoint(Checkpoint.Restart point) {
                sink.restartPoint(point);
            }
        };
        Resume position = from;
        RowAssembler[] rows = {null};
        try {
            while (true) {
                ticket = null;
                nextAttach = 0;
                MessageBuilder builder = own.runUntil(position, counting, this::stop);
                SharedReader.Ticket joined = ticket;
                log.println("caught up at sequence " + joined.boundary().sequence() + " block " + joined.boundary().block()
                        + ", receiving from the shared reader");
                Resume skipTo = position;
                SharedReader.Item item;
                while ((item = shared.take(name, joined)) != null) {
                    try {
                        if (item.point() != null) {
                            sink.restartPoint(item.point());
                            continue;
                        }
                        Transaction tx = item.held().tx;
                        if (rows[0] == null) {
                            rows[0] = new RowAssembler(item.tables());
                        } else {
                            rows[0].tables(item.tables());
                        }
                        if (RedoLogSource.skips(builder, one -> rows[0].count(one, row -> true), tx, skipTo)) {
                            continue;
                        }
                        builder.send(tx, to -> rows[0].assemble(tx, to), item.held().timeNanos, counting::send);
                    } finally {
                        shared.release(name, item);
                    }
                }
                log.println("the shared reader no longer holds this group, reading on its own");
                if (last[0] != null) {
                    position = new Resume(last[0].cScn(), last[0].cIdx());
                }
            }
        } catch (UncheckedIOException e) {
            throw e.getCause();
        } finally {
            shared.detach(name);
        }
    }

    /**
     * 따로 읽기를 끝낼지. 같이 읽는 쪽이 이미 처리한 자리를 지났고, 그쪽이 온전히 갖지 못한 트랜잭션이
     * 열려 있지 않을 때 끝낸다. 그런 트랜잭션이 열려 있으면 대기열을 놓고 나중에 다시 자리를 받는다.
     */
    private boolean stop(long sequence, long block, LongSupplier oldestOpenBegin) {
        long now = System.nanoTime();
        if (ticket != null && !shared.valid(name, ticket)) {
            ticket = null;
        }
        if (ticket == null) {
            if (now < nextAttach) {
                return false;
            }
            ticket = shared.attach(name);
            if (ticket == null) {
                nextAttach = now + ATTACH_RETRY_NANOS;
                return false;
            }
        }
        if (!ticket.boundary().before(sequence, block)) {
            return false;
        }
        long oldest = oldestOpenBegin.getAsLong();
        if (oldest != Scn.NONE && oldest < ticket.coverScn()) {
            shared.detach(name);
            ticket = null;
            nextAttach = now + ATTACH_RETRY_NANOS;
            return false;
        }
        return true;
    }
}
