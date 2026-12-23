package io.redotap.cli;

import io.redotap.common.RedoFormatException;
import io.redotap.common.Scn;
import io.redotap.dict.DictionaryLoader;
import io.redotap.dict.SysCol;
import io.redotap.dict.SysDictionary;
import io.redotap.dict.TableMap;
import io.redotap.output.DictionaryTracker;
import io.redotap.output.RowAssembler;
import io.redotap.output.RowChange;
import io.redotap.output.RowStats;
import io.redotap.output.ValueDecoder;
import io.redotap.parser.RedoRecord;
import io.redotap.reader.RedoFile;
import io.redotap.txn.Transaction;
import io.redotap.txn.TransactionAssembler;
import java.io.IOException;
import java.io.PrintStream;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;

/** rows 명령. 커밋된 트랜잭션의 행 변경과 컬럼 값을 탭 구분 줄로 출력한다. */
public final class RowsCommand {

    private static final int ERRORS_SHOWN = 5;
    private static final int FILE_SHIFT = 22;
    private static final long BLOCK_MASK = 0x3FFFFF;

    private final SysDictionary dict;
    private final List<String> owners;
    private final RowAssembler rows;
    private final ValueDecoder decoder;
    private final DictionaryTracker tracker;
    private long dictionaryRebuilds;
    private long decodeErrors;
    private long valuesWithoutColumn;
    private long unsupportedTypeValues;

    private RowsCommand(SysDictionary dict, List<String> owners, ValueDecoder decoder) {
        this.dict = dict;
        this.owners = owners;
        this.rows = new RowAssembler(TableMap.build(dict, (owner, name) -> true));
        this.decoder = decoder;
        this.tracker = new DictionaryTracker(dict, decoder.databaseCharset(), owners);
    }

    /** DB 에서 사전과 문자셋을 읽고 접속을 닫는다. scn 이 NULL 이면 현재 SCN 으로 읽는다. */
    public static RowsCommand load(String url, String user, String password, List<String> owners, Long scn)
            throws SQLException, RedoFormatException {
        SysDictionary dict;
        DictionaryLoader.DbCharsets charsets;
        try (Connection conn = DriverManager.getConnection(url, user, password)) {
            long at = scn != null ? scn : DictionaryLoader.currentScn(conn);
            dict = DictionaryLoader.load(conn, at, owners);
            DictionaryLoader.loadSystemTables(conn, dict);
            charsets = DictionaryLoader.charsets(conn);
        }
        return new RowsCommand(dict, owners, new ValueDecoder(charsets.database(), charsets.national()));
    }

    /** 헤더 출력 뒤의 본문을 실행하고 종료 코드를 돌려준다. */
    public int run(RedoFile file, String name, PrintStream out, PrintStream err) throws IOException {
        List<Transaction> committed = new ArrayList<>();
        TransactionAssembler assembler = new TransactionAssembler(file.header().majorVersion(), tx -> {
            if (!tx.rolledBack()) {
                committed.add(tx);
            }
        });
        LwnPass.Sink sink = lwn -> {
            for (RedoRecord record : lwn.records()) {
                assembler.add(record);
                for (Transaction tx : committed) {
                    List<RowChange> changes = rows.assemble(tx);
                    for (RowChange row : changes) {
                        // 사전 테이블의 행은 표시를 달리해 낸다.
                        printRow(out, err, tx, row, DictionaryTracker.isSystemTable(row.table()) ? "S" : "");
                    }
                    // 사전을 읽은 시점까지의 변경은 읽은 사전에 이미 들어 있다.
                    if (tx.commitScn() > dict.scn() && tracker.apply(changes)) {
                        rows.tables(TableMap.build(dict, (o, n) -> true));
                        dictionaryRebuilds++;
                    }
                }
                committed.clear();
            }
        };
        int code = LwnPass.run(file, name, "rows             ", sink, s -> {
            s.println("dict_final_begin");
            DictCommand.print(dict, TableMap.build(dict, (o, n) -> !o.equals(DictionaryLoader.SYSTEM_OWNER)), s);
            s.println("dict_final_end");
            TxnsCommand.printStats(s, assembler.stats());
            printStats(s);
            s.println("dict_rows_inserted\t" + tracker.rowsInserted);
            s.println("dict_rows_updated\t" + tracker.rowsUpdated);
            s.println("dict_rows_deleted\t" + tracker.rowsDeleted);
            s.println("dict_rows_unchanged\t" + tracker.rowsUnchanged);
            s.println("dict_rows_not_held\t" + tracker.rowsNotHeld);
            s.println("dict_rows_failed\t" + tracker.rowsFailed);
            s.println("dict_rebuilds\t" + dictionaryRebuilds);
        }, out, err);
        out.flush();
        int ownerCode = DictCommand.checkOwners(dict, owners, err);
        return code != Outcome.EXIT_OK ? code : ownerCode;
    }

    private void printRow(PrintStream out, PrintStream err, Transaction tx, RowChange row, String tag) {
        out.println(String.join("\t", tag + "R", tx.xid().toString(), Scn.toString(tx.commitScn()),
                row.kind().name().substring(0, 1), row.table().owner(), row.table().name(), Long.toString(row.obj()),
                Long.toString(row.dataObj()), Long.toString(row.bdba() >>> FILE_SHIFT),
                Long.toString(row.bdba() & BLOCK_MASK), Integer.toString(row.slot())));
        SysCol[] columns = new SysCol[row.before().length];
        for (SysCol c : row.table().columns()) {
            if (c.segCol() <= columns.length) {
                columns[c.segCol() - 1] = c;
            }
        }
        for (int i = 0; i < columns.length; i++) {
            printValue(out, err, row, columns[i], tag, "B", row.before()[i]);
            printValue(out, err, row, columns[i], tag, "A", row.after()[i]);
        }
    }

    /** value 가 NULL 이면 redo 에 없는 값이라 내지 않는다. */
    private void printValue(PrintStream out, PrintStream err, RowChange row, SysCol column, String tag, String side,
            byte[] value) {
        if (value == null) {
            return;
        }
        if (column == null) {
            valuesWithoutColumn++;
            return;
        }
        String hex = "-";
        String text = "NULL";
        if (value.length > 0) {
            hex = HexFormat.of().formatHex(value);
            text = decode(err, row, column, value);
        }
        out.println(String.join("\t", tag + "C", side, Integer.toString(column.segCol()), Integer.toString(column.type()), hex,
                text, column.name()));
    }

    private String decode(PrintStream err, RowChange row, SysCol column, byte[] value) {
        if (!ValueDecoder.supports(column.type())) {
            unsupportedTypeValues++;
            return "?";
        }
        try {
            return escape(decoder.decode(column, value));
        } catch (RedoFormatException e) {
            if (++decodeErrors <= ERRORS_SHOWN) {
                err.println("error: decode " + row.table().fullName() + "." + column.name() + ": " + e.getMessage());
            }
            return "!";
        }
    }

    private static String escape(String value) {
        return value.replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n").replace("\r", "\\r");
    }

    private void printStats(PrintStream out) {
        RowStats stats = rows.stats();
        for (Field f : RowStats.class.getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers()) || f.isSynthetic()) {
                continue;
            }
            String key = f.getName().replaceAll("([A-Z])", "_$1").toLowerCase(Locale.ROOT);
            try {
                out.println("row_" + key + "\t" + f.getLong(stats));
            } catch (IllegalAccessException e) {
                throw new IllegalStateException("cannot read row statistic " + f.getName(), e);
            }
        }
        out.println("row_decode_errors\t" + decodeErrors);
        out.println("row_values_without_column\t" + valuesWithoutColumn);
        out.println("row_unsupported_type_values\t" + unsupportedTypeValues);
    }
}
