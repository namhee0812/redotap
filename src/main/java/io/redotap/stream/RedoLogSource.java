package io.redotap.stream;

import io.redotap.common.RedoFormatException;
import io.redotap.common.Scn;
import io.redotap.dict.DictionaryCodec;
import io.redotap.dict.DictionaryLoader;
import io.redotap.dict.SysDictionary;
import io.redotap.output.EventJson;
import io.redotap.output.MessageBuilder;
import io.redotap.output.RowPipeline;
import io.redotap.output.TableFilter;
import io.redotap.output.ValueDecoder;
import io.redotap.parser.Lwn;
import io.redotap.parser.LwnReader;
import io.redotap.parser.RedoRecord;
import io.redotap.reader.BlockCursor;
import io.redotap.reader.BlockStatus;
import io.redotap.reader.RedoFile;
import io.redotap.reader.RedoFileHeader;
import io.redotap.txn.Transaction;
import io.redotap.txn.TransactionAssembler;
import io.redotap.txn.TxSwap;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.io.PrintStream;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;

/**
 * redo 로그를 시퀀스 순서로 이어 읽어 메시지를 만든다. 쓰이고 있는 로그의 끝에 닿으면 새로 쓰이기를 기다리고,
 * 로그가 닫히면 다음 시퀀스로 넘어간다.
 * 부를 때마다 체크포인트의 시작 시퀀스부터 다시 읽는다. 같은 로그를 같은 사전으로 읽으므로 같은 위치가 나온다.
 */
public final class RedoLogSource implements MessageSource {


    private final LogFinder finder;
    private final Checkpoint checkpoint;
    private final DictionarySource dictionaries;
    private final TableFilter filter;
    /** NULL 이면 큰 트랜잭션도 메모리에만 둔다. */
    private final TxSwap swap;
    private final PrintStream log;
    private final long pollMillis;

    /** pollMillis 는 로그 끝에서 새 redo 를 다시 확인하기까지 쉬는 시간이다. */
    public RedoLogSource(LogFinder finder, DictionarySource dictionaries, Checkpoint checkpoint, TableFilter filter,
            PrintStream log, long pollMillis, TxSwap swap) {
        this.swap = swap;
        this.finder = finder;
        this.dictionaries = dictionaries;
        this.checkpoint = checkpoint;
        this.filter = filter;
        this.log = log;
        this.pollMillis = pollMillis;
    }

    /** redo 의 시각 원값을 epoch 나노초로 바꾼다. 원값은 DB 서버의 지역 시각이라 실행 환경의 시간대로 읽는다. */
    public static long timeNanos(long raw) {
        long t = raw;
        int second = (int) (t % 60);
        t /= 60;
        int minute = (int) (t % 60);
        t /= 60;
        int hour = (int) (t % 24);
        t /= 24;
        int day = (int) (t % 31) + 1;
        t /= 31;
        int month = (int) (t % 12) + 1;
        t /= 12;
        int year = (int) t + 1988;
        return LocalDateTime.of(year, month, day, hour, minute, second).atZone(ZoneId.systemDefault()).toEpochSecond()
                * 1_000_000_000L;
    }

    /** 읽는 동안의 상태. 첫 파일을 열 때 만든다. */
    private final class Reading {
        final SysDictionary dict;
        final RowPipeline rows;
        final MessageBuilder builder;
        final TransactionAssembler assembler;
        final List<Transaction> committed = new ArrayList<>();
        /** 읽은 로그의 첫 SCN → 시퀀스. 트랜잭션이 시작한 로그를 찾는 데 쓴다. */
        final TreeMap<Long, Long> firstScns = new TreeMap<>();

        /** 마지막으로 알린 다시 시작할 자리의 시퀀스. */
        long pointSequence;
        /** 메시지를 보낸 마지막 트랜잭션의 커밋 SCN. 그 뒤로 자리를 알렸으면 {@link Scn#NONE}. */
        long sentScn = Scn.NONE;

        /** saved 가 NULL 이면 사전을 DB 에서 로그의 첫 SCN 시점으로 읽는다. */
        Reading(RedoFileHeader header, byte[] saved) throws SQLException, RedoFormatException, IOException {
            dict = saved != null ? DictionaryCodec.decode(saved) : dictionaries.load(header.firstScn());
            DictionaryLoader.DbCharsets charsets = dictionaries.charsets();
            pointSequence = header.sequence();
            ValueDecoder decoder = new ValueDecoder(charsets.database(), charsets.national());
            rows = new RowPipeline(dict, decoder.databaseCharset(), filter);
            for (String missing : rows.missingTables()) {
                log.println("table " + missing + " is not in the dictionary");
            }
            builder = new MessageBuilder(new EventJson(header.dbName(), decoder), filter);
            assembler = new TransactionAssembler(header.majorVersion(), tx -> {
                if (!tx.rolledBack()) {
                    committed.add(tx);
                } else if (tx.swapWritten() > 0) {
                    log.println("transaction " + tx.xid() + " was rolled back, " + tx.swapWritten()
                            + " bytes had been written to " + swap.dir());
                }
            }, swap);
            assembler.objectFilter(rows::wants);
        }

        /**
         * next 를 처리하기 직전에 부른다. next 와 열려 있는 트랜잭션 중 가장 먼저 시작한 것이 든 로그가
         * 앞서 알린 것보다 뒤면 지금의 사전과 함께 알린다. 지금의 사전에는 sentScn 까지의 커밋이 전부 들어 있다.
         */
        void offerPoint(Transaction next, Sink sink) {
            if (sentScn == Scn.NONE || next.commitScn() <= sentScn) {
                return;
            }
            long oldest = assembler.oldestOpenBeginScn();
            if (oldest == Scn.NONE || next.beginScn() < oldest) {
                oldest = next.beginScn();
            }
            var entry = firstScns.floorEntry(oldest);
            long from = entry == null ? firstScns.firstEntry().getValue() : entry.getValue();
            if (from > pointSequence) {
                sink.restartPoint(new Checkpoint.Restart(from, sentScn, DictionaryCodec.encode(dict, sentScn)));
                pointSequence = from;
            }
            sentScn = Scn.NONE;
        }
    }

    @Override
    public void run(Resume from, Sink sink) throws IOException, RedoFormatException, SQLException, InterruptedException {
        // 내려 둔 파일은 이어 쓰지 않는다. 읽기를 시작할 때마다 redo 에서 다시 만든다.
        if (swap != null) {
            swap.clear();
        }
        try {
            read(from, sink);
        } catch (UncheckedIOException e) {
            throw e.getCause();
        } finally {
            if (swap != null) {
                swap.clear();
            }
        }
    }

    private void read(Resume from, Sink sink) throws IOException, RedoFormatException, SQLException, InterruptedException {
        Checkpoint.Restart saved = checkpoint.restart();
        long sequence = saved != null ? saved.sequence() : finder.sequenceOf(from.scn());
        // 맨 처음에는 지금 열려 있는 트랜잭션이 시작한 로그부터 읽는다. 그래야 그 트랜잭션이 통째로 잡힌다.
        long requested = sequence;
        if (saved == null) {
            sequence = firstSequence(from.scn(), requested);
        }
        if (saved != null && from.scn() < saved.scn()) {
            throw new RedoFormatException("requested SCN " + from.scn() + " is before the restart point at sequence "
                    + sequence + ", SCN " + saved.scn());
        }
        log.println("reading from sequence " + sequence + (saved != null && saved.dictionary() != null
                ? " with the dictionary saved at SCN " + saved.scn() : ""));
        Reading reading = null;
        long block = RedoFile.FIRST_DATA_BLOCK;
        Path path = null;
        while (true) {
            boolean progress = false;
            boolean closed = false;
            boolean partial = false;
            if (path == null) {
                path = locate(sequence);
            }
            if (path != null) {
                try (RedoFile file = RedoFile.open(path)) {
                    RedoFileHeader header = file.header();
                    // 온라인 로그가 다음 시퀀스로 재사용됐으면 아카이브된 것을 다시 찾는다. 읽던 블록부터 이어 읽는다.
                    if (header.sequence() != sequence) {
                        path = null;
                    } else {
                        if (reading == null) {
                            if (from.scn() < header.firstScn()) {
                                throw new RedoFormatException("requested SCN " + from.scn() + " is before sequence "
                                        + sequence + " which starts at SCN " + header.firstScn());
                            }
                            try {
                                reading = new Reading(header, saved == null ? null : saved.dictionary());
                            } catch (SQLException e) {
                                if (sequence == requested) {
                                    throw e;
                                }
                                log.println("dictionary as of sequence " + sequence + " is not available, reading from sequence "
                                        + requested + ": transactions that began before it are not captured: " + e.getMessage().trim());
                                sequence = requested;
                                path = null;
                                continue;
                            }
                            if (saved == null) {
                                // 이 뒤로는 DB 에서 지난 시점의 사전을 다시 읽지 않아도 된다.
                                checkpoint.restart(new Checkpoint.Restart(sequence, header.firstScn(),
                                        DictionaryCodec.encode(reading.dict, header.firstScn())));
                            }
                        }
                        reading.firstScns.put(header.firstScn(), sequence);
                        BlockCursor cursor = file.cursor(block);
                        LwnReader reader = new LwnReader(cursor);
                        for (Lwn lwn = reader.next(); lwn != null; lwn = reader.next()) {
                            progress = true;
                            process(reading, lwn, from, sink);
                        }
                        // 완성된 묶음까지만 처리했다. 다음에는 그 뒤부터 다시 읽는다.
                        block = reader.nextLwnBlock();
                        partial = reader.partial();
                        if (cursor.stopStatus() == BlockStatus.OVERWRITTEN) {
                            path = null;
                        } else {
                            closed = header.nextScn() != Scn.NONE;
                        }
                    }
                } catch (NoSuchFileException e) {
                    path = null;
                }
            }
            if (closed && !progress) {
                // 닫힌 로그를 한 번 더 읽어도 새 것이 없었다. 다 읽은 것이다.
                if (partial) {
                    throw new RedoFormatException("sequence " + sequence + " ends in the middle of an lwn at block " + block);
                }
                sequence++;
                block = RedoFile.FIRST_DATA_BLOCK;
                path = null;
                log.println("moving to sequence " + sequence);
            } else if (!progress) {
                Thread.sleep(pollMillis);
            }
            if (Thread.interrupted()) {
                throw new InterruptedException();
            }
        }
    }

    /**
     * 맨 처음 읽을 시퀀스. 요청한 SCN 보다 먼저 시작해 아직 열려 있는 트랜잭션이 있으면 그것이 시작한 로그다.
     * 그 로그가 없으면 요청한 SCN 의 로그부터 읽고, 그 트랜잭션은 잡지 못한다고 적는다.
     */
    private long firstSequence(long scn, long requested) throws SQLException {
        long oldest = finder.oldestOpenScn();
        if (oldest == 0 || oldest >= scn) {
            return requested;
        }
        long earlier;
        try {
            earlier = finder.sequenceOf(oldest);
        } catch (SQLException e) {
            log.println("a transaction is open since SCN " + oldest + " and its log is not available, reading from sequence "
                    + requested + ": transactions that began before it are not captured");
            return requested;
        }
        if (earlier < requested) {
            log.println("a transaction is open since SCN " + oldest + ", reading from sequence " + earlier);
            return earlier;
        }
        return requested;
    }

    /** 헤더의 시퀀스가 맞는 첫 후보. 없으면 NULL. */
    private Path locate(long sequence) throws SQLException {
        for (Path candidate : finder.find(sequence)) {
            try (RedoFile file = RedoFile.open(candidate)) {
                if (file.header().sequence() == sequence) {
                    return candidate;
                }
            } catch (IOException | RedoFormatException e) {
                // 다음 후보를 본다. 지워진 아카이브나 재사용 중인 온라인 로그가 그렇다.
            }
        }
        return null;
    }

    /** 받는 쪽이 이미 받은 트랜잭션인지. 순번까지 봐야 하면 행 수를 먼저 세고, 건너뛸 때는 그 순번을 쓴다. */
    private static boolean skips(Reading reading, Transaction tx, Resume from) throws RedoFormatException {
        if (!from.needsLastIndex(tx.commitScn())) {
            return from.skips(tx.commitScn(), 0);
        }
        long size = reading.builder.size(tx, reading.rows.countOutput(tx));
        if (size == 0) {
            return true;
        }
        if (from.skips(tx.commitScn(), reading.builder.firstIdx(tx) + size - 1)) {
            reading.builder.skip(tx, size);
            return true;
        }
        return false;
    }

    private void process(Reading reading, Lwn lwn, Resume from, Sink sink)
            throws RedoFormatException, IOException {
        long time = timeNanos(lwn.timestamp());
        for (RedoRecord record : lwn.records()) {
            reading.assembler.add(record);
            for (Transaction tx : reading.committed) {
                reading.offerPoint(tx, sink);
                try {
                    if (skips(reading, tx, from)) {
                        // 보내지 않아도 사전 변경은 반영해야 한다.
                        reading.rows.process(tx, row -> { });
                        continue;
                    }
                    if (reading.builder.send(tx, to -> reading.rows.process(tx, to), time, sink::send) > 0) {
                        reading.sentScn = tx.commitScn();
                    }
                } finally {
                    if (tx.swapWritten() > 0) {
                        log.println("transaction " + tx.xid() + " was committed with " + tx.opCount() + " operations, "
                                + tx.swapWritten() + " bytes had been written to " + swap.dir());
                    }
                    tx.discard();
                }
            }
            reading.committed.clear();
        }
    }
}
