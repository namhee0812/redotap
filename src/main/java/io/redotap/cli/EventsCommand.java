package io.redotap.cli;

import io.redotap.common.RedoFormatException;
import io.redotap.dict.DictionaryLoader;
import io.redotap.dict.SysDictionary;
import io.redotap.output.EventJson;
import io.redotap.output.MessageBuilder;
import io.redotap.output.TableFilter;
import io.redotap.output.RowPipeline;
import io.redotap.output.ValueDecoder;
import io.redotap.parser.Lwn;
import io.redotap.parser.LwnReader;
import io.redotap.parser.RedoRecord;
import io.redotap.reader.RedoFile;
import io.redotap.stream.RedoLogSource;
import io.redotap.stream.ThreadMerger;
import io.redotap.txn.Transaction;
import io.redotap.txn.TransactionAssembler;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.io.PrintStream;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.TreeMap;

/**
 * events 명령. 커밋된 트랜잭션을 스트림으로 보낼 JSON 메시지로 바꿔 한 줄에 하나씩 출력한다.
 * 대상 테이블의 행 변경이 없는 트랜잭션은 내지 않는다.
 */
public final class EventsCommand {

    private final SysDictionary dict;
    private final List<String> owners;
    private final TableFilter filter;
    private final RowPipeline rows;
    private final ValueDecoder decoder;
    private long transactions;
    private long messages;

    private EventsCommand(SysDictionary dict, TableFilter filter, ValueDecoder decoder) {
        this.filter = filter;
        List<String> owners = List.copyOf(filter.owners());
        this.dict = dict;
        this.owners = owners;
        this.rows = new RowPipeline(dict, decoder.databaseCharset(), filter);
        this.decoder = decoder;
    }

    /** DB 에서 사전과 문자셋을 읽고 접속을 닫는다. scn 이 NULL 이면 현재 SCN 으로 읽는다. */
    public static EventsCommand load(String url, String user, String password, TableFilter filter, Long scn)
            throws SQLException, RedoFormatException {
        SysDictionary dict;
        DictionaryLoader.DbCharsets charsets;
        try (Connection conn = DriverManager.getConnection(url, user, password)) {
            long at = scn != null ? scn : DictionaryLoader.currentScn(conn);
            dict = DictionaryLoader.load(conn, at, filter.owners());
            DictionaryLoader.loadSystemTables(conn, dict);
            charsets = DictionaryLoader.charsets(conn);
        }
        return new EventsCommand(dict, filter, new ValueDecoder(charsets.database(), charsets.national()));
    }

    static long timeNanos(long raw) {
        return RedoLogSource.timeNanos(raw);
    }

    /** 헤더 출력 뒤의 본문을 실행하고 종료 코드를 돌려준다. */
    public int run(RedoFile file, String name, PrintStream out, PrintStream err) throws IOException {
        EventJson json = new EventJson(file.header().dbName(), decoder);
        List<Transaction> committed = new ArrayList<>();
        TransactionAssembler assembler = new TransactionAssembler(file.header().majorVersion(), tx -> {
            if (!tx.rolledBack()) {
                committed.add(tx);
            }
        });
        assembler.objectFilter(rows::wants);
        MessageBuilder builder = new MessageBuilder(json, filter);
        LwnPass.Sink sink = lwn -> {
            long time = timeNanos(lwn.timestamp());
            for (RedoRecord record : lwn.records()) {
                assembler.add(record);
                for (Transaction tx : committed) {
                    long built;
                    try {
                        built = builder.send(tx, to -> rows.process(tx, to), time, m -> out.println(m.json()));
                    } catch (IOException e) {
                        // 출력 스트림에 쓰는 것이라 나오지 않는다.
                        throw new UncheckedIOException(e);
                    }
                    transactions += built == 0 ? 0 : 1;
                    messages += built;
                }
                committed.clear();
            }
        };
        int code = LwnPass.run(file, name, "events           ", sink, s -> {
            TxnsCommand.printStats(s, assembler.stats());
            s.println("event_transactions\t" + transactions);
            s.println("event_messages\t" + messages);
            s.println("event_values_failed\t" + json.valuesFailed);
            s.println("event_values_unsupported\t" + json.valuesUnsupported);
            s.println("event_region_zones_as_utc\t" + decoder.regionZonesAsUtc);
            s.println("row_rows_incomplete\t" + rows.stats().rowsIncomplete);
            s.println("row_rows_unsupported\t" + rows.stats().rowsUnsupported);
            s.println("dict_rows_failed\t" + rows.tracker().rowsFailed);
            s.println("dict_rebuilds\t" + rows.rebuilds());
        }, out, err);
        out.flush();
        int ownerCode = DictCommand.checkOwners(dict, owners, err);
        return code != Outcome.EXIT_OK ? code : ownerCode;
    }

    /**
     * 여러 redo 스레드의 파일을 합쳐 읽어 메시지를 출력한다. 같은 스레드의 파일은 시퀀스 순서로 잇는다.
     * 파일이 끝난 스레드는 더 기다리지 않는다.
     */
    public int runMerged(List<RedoFile> files, PrintStream out, PrintStream err) throws IOException {
        TreeMap<Integer, List<RedoFile>> byThread = new TreeMap<>();
        for (RedoFile file : files) {
            byThread.computeIfAbsent(file.header().thread(), t -> new ArrayList<>()).add(file);
        }
        TreeMap<Integer, LwnReader> readers = new TreeMap<>();
        for (List<RedoFile> list : byThread.values()) {
            list.sort(Comparator.comparingLong(f -> f.header().sequence()));
        }
        RedoFile any = files.get(0);
        EventJson json = new EventJson(any.header().dbName(), decoder);
        List<Transaction> committed = new ArrayList<>();
        TransactionAssembler assembler = new TransactionAssembler(any.header().majorVersion(), tx -> {
            if (!tx.rolledBack()) {
                committed.add(tx);
            }
        });
        assembler.objectFilter(rows::wants);
        MessageBuilder builder = new MessageBuilder(json, filter);
        ThreadMerger merger = new ThreadMerger(List.copyOf(byThread.keySet()));
        ThreadMerger.Out sink = (thread, raw, record) -> {
            assembler.add(record);
            for (Transaction tx : committed) {
                long built = builder.send(tx, to -> rows.process(tx, to), timeNanos(raw), m -> out.println(m.json()));
                transactions += built == 0 ? 0 : 1;
                messages += built;
            }
            committed.clear();
        };
        long lwns = 0;
        long pendingMax = 0;
        try {
            for (int thread = merger.behind(); thread >= 0; thread = merger.behind()) {
                Lwn lwn = null;
                List<RedoFile> list = byThread.get(thread);
                while (lwn == null && !list.isEmpty()) {
                    LwnReader reader = readers.get(thread);
                    if (reader == null) {
                        reader = new LwnReader(list.get(0).cursor(RedoFile.FIRST_DATA_BLOCK));
                        readers.put(thread, reader);
                    }
                    lwn = reader.next();
                    if (lwn == null) {
                        if (reader.partial()) {
                            throw new RedoFormatException("thread " + thread + " sequence " + list.get(0).header().sequence()
                                    + " ends in the middle of an lwn");
                        }
                        list.remove(0);
                        readers.remove(thread);
                    }
                }
                if (lwn == null) {
                    merger.end(thread);
                } else {
                    lwns++;
                    merger.add(thread, lwn);
                }
                merger.drain(sink);
                pendingMax = Math.max(pendingMax, merger.pending());
            }
        } catch (RedoFormatException e) {
            out.flush();
            err.println("error: " + e.getMessage());
            return Outcome.EXIT_ERROR;
        }
        TxnsCommand.printStats(out, assembler.stats());
        out.println("event_transactions\t" + transactions);
        out.println("event_messages\t" + messages);
        out.println("event_values_failed\t" + json.valuesFailed);
        out.println("event_values_unsupported\t" + json.valuesUnsupported);
        out.println("row_rows_incomplete\t" + rows.stats().rowsIncomplete);
        out.println("dict_rows_failed\t" + rows.tracker().rowsFailed);
        out.println("merge_threads\t" + byThread.size());
        out.println("merge_lwns\t" + lwns);
        out.println("merge_pending_max\t" + pendingMax);
        out.println("merge_pending_left\t" + merger.pending());
        out.println("merge_late_records\t" + merger.lateRecords());
        out.println("merge            complete");
        out.flush();
        int ownerCode = DictCommand.checkOwners(dict, owners, err);
        return merger.pending() != 0 || merger.lateRecords() != 0 ? Outcome.EXIT_ERROR : ownerCode;
    }
}
