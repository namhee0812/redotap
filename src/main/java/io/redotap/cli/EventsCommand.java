package io.redotap.cli;

import io.redotap.common.RedoFormatException;
import io.redotap.dict.DictionaryLoader;
import io.redotap.dict.SysDictionary;
import io.redotap.output.DictionaryTracker;
import io.redotap.output.EventJson;
import io.redotap.output.RowChange;
import io.redotap.output.RowPipeline;
import io.redotap.output.ValueDecoder;
import io.redotap.parser.RedoRecord;
import io.redotap.reader.RedoFile;
import io.redotap.txn.Transaction;
import io.redotap.txn.TransactionAssembler;
import java.io.IOException;
import java.io.PrintStream;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

/**
 * events 명령. 커밋된 트랜잭션을 스트림으로 보낼 JSON 메시지로 바꿔 한 줄에 하나씩 출력한다.
 * 대상 테이블의 행 변경이 없는 트랜잭션은 내지 않는다.
 */
public final class EventsCommand {

    private final SysDictionary dict;
    private final List<String> owners;
    private final RowPipeline rows;
    private final ValueDecoder decoder;
    private long transactions;
    private long messages;

    private EventsCommand(SysDictionary dict, List<String> owners, ValueDecoder decoder) {
        this.dict = dict;
        this.owners = owners;
        this.rows = new RowPipeline(dict, decoder.databaseCharset(), owners);
        this.decoder = decoder;
    }

    /** DB 에서 사전과 문자셋을 읽고 접속을 닫는다. scn 이 NULL 이면 현재 SCN 으로 읽는다. */
    public static EventsCommand load(String url, String user, String password, List<String> owners, Long scn)
            throws SQLException, RedoFormatException {
        SysDictionary dict;
        DictionaryLoader.DbCharsets charsets;
        try (Connection conn = DriverManager.getConnection(url, user, password)) {
            long at = scn != null ? scn : DictionaryLoader.currentScn(conn);
            dict = DictionaryLoader.load(conn, at, owners);
            DictionaryLoader.loadSystemTables(conn, dict);
            charsets = DictionaryLoader.charsets(conn);
        }
        return new EventsCommand(dict, owners, new ValueDecoder(charsets.database(), charsets.national()));
    }

    /** redo 의 시각 원값을 epoch 나노초로 바꾼다. 원값은 DB 서버의 지역 시각이라 실행 환경의 시간대로 읽는다. */
    static long timeNanos(long raw) {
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

    /** 헤더 출력 뒤의 본문을 실행하고 종료 코드를 돌려준다. */
    public int run(RedoFile file, String name, PrintStream out, PrintStream err) throws IOException {
        EventJson json = new EventJson(file.header().dbName(), decoder);
        List<Transaction> committed = new ArrayList<>();
        TransactionAssembler assembler = new TransactionAssembler(file.header().majorVersion(), tx -> {
            if (!tx.rolledBack()) {
                committed.add(tx);
            }
        });
        // 위치의 순번은 같은 커밋 SCN 안에서 이어진다.
        long[] position = {-1, 0};
        LwnPass.Sink sink = lwn -> {
            long time = timeNanos(lwn.timestamp());
            for (RedoRecord record : lwn.records()) {
                assembler.add(record);
                for (Transaction tx : committed) {
                    List<RowChange> changes = new ArrayList<>(rows.process(tx));
                    changes.removeIf(row -> DictionaryTracker.isSystemTable(row.table()));
                    if (changes.isEmpty()) {
                        continue;
                    }
                    if (position[0] != tx.commitScn()) {
                        position[0] = tx.commitScn();
                        position[1] = 0;
                    }
                    transactions++;
                    out.println(json.begin(head(tx, time, position)));
                    long num = 0;
                    for (RowChange row : changes) {
                        out.println(json.row(head(tx, time, position), row, num++));
                    }
                    out.println(json.commit(head(tx, time, position)));
                    messages += changes.size() + 2;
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

    private static EventJson.Head head(Transaction tx, long time, long[] position) {
        return new EventJson.Head(tx.commitScn(), time, tx.xid(), position[0], position[1]++);
    }
}
