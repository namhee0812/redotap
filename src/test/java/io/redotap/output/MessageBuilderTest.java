package io.redotap.output;

import static io.redotap.testutil.RedoFileBuilder.concat;
import static io.redotap.testutil.RowRedo.ascii;
import static io.redotap.testutil.RowRedo.kdoDelete;
import static io.redotap.testutil.RowRedo.kdoInsert;
import static io.redotap.testutil.RowRedo.suppHead;
import static io.redotap.testutil.TxRedo.begin;
import static io.redotap.testutil.TxRedo.commit;
import static io.redotap.testutil.TxRedo.ddl;
import static io.redotap.testutil.TxRedo.rowWith;
import static io.redotap.testutil.TxRedo.undoWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.redotap.common.RedoFormatException;
import io.redotap.dict.SysCol;
import io.redotap.dict.SysDictionary;
import io.redotap.dict.SysObj;
import io.redotap.dict.SysTab;
import io.redotap.dict.SysUser;
import io.redotap.dict.TableMap;
import io.redotap.output.MessageBuilder.Message;
import io.redotap.parser.TestRecords;
import io.redotap.txn.Transaction;
import io.redotap.txn.TransactionAssembler;
import java.nio.charset.StandardCharsets;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class MessageBuilderTest {

    private static final long OBJ = 500;
    private static final long BDBA = 0x01000010L;
    private static final int WHOLE = 0x2C;

    private final List<Transaction> ended = new ArrayList<>();
    private final TransactionAssembler assembler = new TransactionAssembler(19, ended::add);
    private RowAssembler rows;
    private MessageBuilder builder;
    private long scn = 100;

    @BeforeEach
    void setUp() throws RedoFormatException {
        SysDictionary dict = new SysDictionary(1);
        dict.put(new SysUser("u", 100, "APP"));
        dict.put(new SysObj("o", 100, OBJ, OBJ + 1, "T", SysObj.TYPE_TABLE, 0));
        dict.put(new SysTab("t", OBJ, OBJ + 1, 4, 0, 0, 0));
        for (int i = 1; i <= 2; i++) {
            dict.put(new SysCol("c" + i, OBJ, i, i, i, "C" + i, 1, 10, SysCol.NO_VALUE, SysCol.NO_VALUE, 1, 873, true, 0));
        }
        rows = new RowAssembler(TableMap.build(dict, (owner, name) -> true));
        builder = new MessageBuilder(new EventJson("DB", new ValueDecoder("AL32UTF8", "AL16UTF16")), List.of("APP"));
    }

    private void add(byte[]... vectors) throws RedoFormatException {
        assembler.add(TestRecords.record(++scn, concat(vectors)));
    }

    private void insert(int sqn, int slot) throws RedoFormatException {
        add(undoWith(2, 3, sqn, OBJ, kdoDelete(3, BDBA, slot), suppHead(WHOLE, 0, 1, 1, BDBA, slot)),
                rowWith(2, kdoInsert(2, BDBA, WHOLE, 2, slot), ascii("a"), ascii("b")));
    }

    private static byte[] sql(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private List<Message> build(int index) throws RedoFormatException {
        Transaction tx = ended.get(index);
        List<Message> out = new ArrayList<>();
        try {
            long sent = builder.send(tx, to -> rows.assemble(tx, to), 5, out::add);
            assertEquals(out.size(), sent);
        } catch (IOException e) {
            throw new AssertionError(e);
        }
        return out;
    }

    private static List<String> positions(List<Message> messages) {
        return messages.stream().map(m -> m.cScn() + "." + m.cIdx()).toList();
    }

    @Test
    void ddlOnlyTransactionIsSentBetweenBeginAndCommit() throws Exception {
        add(begin(2, 3, 7));
        add(ddl(2, 3, 7, 1, 1, 1, "APP", "T2", 600, sql("create table t2 (\n  id number,\n  v varchar2(10) default \"x\")")));
        add(commit(2, 3, 7, 0));
        List<Message> out = build(0);
        assertEquals(List.of("103.0", "103.1", "103.2"), positions(out));
        assertTrue(out.get(0).json().endsWith("\"payload\":[{\"op\":\"begin\"}]}"));
        assertTrue(out.get(1).json().endsWith("\"c_scn\":103,\"c_idx\":1,\"payload\":[{\"op\":\"ddl\","
                + "\"schema\":{\"owner\":\"APP\",\"table\":\"T2\",\"obj\":600},\"num\":0,"
                + "\"sql\":\"create table t2 (\\n  id number,\\n  v varchar2(10) default \\\"x\\\")\"}]}"), out.get(1).json());
        assertTrue(out.get(2).json().endsWith("\"payload\":[{\"op\":\"commit\"}]}"));
    }

    @Test
    void ddlOfAnOwnerThatIsNotATargetIsNotSent() throws Exception {
        add(begin(2, 3, 7));
        add(ddl(2, 3, 7, 85, 1, 1, "SYS", "WRI$_X", 9000, sql("truncate table wri$_x")));
        add(commit(2, 3, 7, 0));
        assertEquals(List.of(), build(0));
    }

    @Test
    void transactionWithNothingToSendUsesNoPosition() throws Exception {
        add(begin(2, 3, 7));
        add(ddl(2, 3, 7, 85, 1, 1, "SYS", "WRI$_X", 9000, sql("truncate table wri$_x")));
        add(commit(2, 3, 7, 0));
        add(begin(2, 3, 8));
        insert(8, 1);
        add(commit(2, 3, 8, 0));
        assertEquals(List.of(), build(0));
        assertEquals(List.of("106.0", "106.1", "106.2"), positions(build(1)));
    }

    @Test
    void ddlsComeBeforeRowsAndShareTheNumbering() throws Exception {
        add(begin(2, 3, 7));
        insert(7, 1);
        add(ddl(2, 3, 7, 15, 1, 1, "APP", "T", OBJ, sql("alter table t add (c3 number)")));
        add(ddl(2, 3, 7, 17, 1, 1, "APP", "T", OBJ, sql("grant select on t to x")));
        add(commit(2, 3, 7, 0));
        List<Message> out = build(0);
        assertEquals(5, out.size());
        assertTrue(out.get(1).json().contains("\"op\":\"ddl\"") && out.get(1).json().contains("\"num\":0"));
        assertTrue(out.get(2).json().contains("\"op\":\"ddl\"") && out.get(2).json().contains("\"num\":1"));
        assertTrue(out.get(3).json().contains("\"op\":\"c\"") && out.get(3).json().contains("\"num\":2"));
    }

    @Test
    void indexContinuesAcrossTransactionsOfTheSameCommitScnAndRestartsOnANewOne() throws Exception {
        add(begin(2, 3, 7));
        add(begin(4, 5, 9));
        insert(7, 1);
        // 두 트랜잭션의 커밋을 한 레코드에 넣어 커밋 SCN 을 같게 한다.
        add(commit(2, 3, 7, 0), commit(4, 5, 9, 0));
        add(begin(2, 3, 8));
        insert(8, 2);
        add(commit(2, 3, 8, 0));
        assertEquals(List.of("104.0", "104.1", "104.2"), positions(build(0)));
        assertEquals(List.of(), build(1));
        assertEquals(List.of("107.0", "107.1", "107.2"), positions(build(2)));
    }

    @Test
    void skippedTransactionUsesItsPositions() throws Exception {
        add(begin(2, 3, 7));
        add(begin(4, 5, 9));
        insert(7, 1);
        add(ddl(4, 5, 9, 15, 1, 1, "APP", "T", OBJ, sql("alter table t add (c3 number)")));
        add(commit(2, 3, 7, 0), commit(4, 5, 9, 0));
        Transaction first = ended.get(0);
        long size = builder.size(first, 1);
        assertEquals(3, size);
        assertEquals(0, builder.firstIdx(first));
        builder.skip(first, size);
        assertEquals(3, builder.firstIdx(ended.get(1)));
        assertEquals(List.of("105.3", "105.4", "105.5"), positions(build(1)));
    }

    @Test
    void sizeIsZeroWhenThereIsNothingToSend() throws Exception {
        add(begin(2, 3, 7));
        add(ddl(2, 3, 7, 85, 1, 1, "SYS", "WRI$_X", 9000, sql("truncate table wri$_x")));
        add(commit(2, 3, 7, 0));
        assertEquals(0, builder.size(ended.get(0), 0));
    }

    @Test
    void eachMessageIsHandedOverBeforeTheNextIsBuilt() throws Exception {
        add(begin(2, 3, 7));
        insert(7, 1);
        insert(7, 2);
        add(commit(2, 3, 7, 0));
        Transaction tx = ended.get(0);
        List<Message> got = new ArrayList<>();
        long[] assembled = {0};
        IOException failure = assertThrows(IOException.class, () -> builder.send(tx, to -> rows.assemble(tx, row -> {
            assembled[0]++;
            to.accept(row);
        }), 5, m -> {
            if (got.size() == 2) {
                throw new IOException("closed");
            }
            got.add(m);
        }));
        assertEquals("closed", failure.getMessage());
        // begin 과 첫 행까지 나갔고, 둘째 행을 넘기다 끊겼다.
        assertEquals(List.of("104.0", "104.1"), positions(got));
        assertEquals(2, assembled[0]);
    }

    @Test
    void ddlOfATableThatIsNotListedIsNotSent() throws Exception {
        builder = new MessageBuilder(new EventJson("DB", new ValueDecoder("AL32UTF8", "AL16UTF16")),
                new TableFilter(List.of("APP"), List.of("APP.T")));
        add(begin(2, 3, 7));
        add(ddl(2, 3, 7, 1, 1, 1, "APP", "T2", 600, sql("create table t2 (id number)")));
        add(ddl(2, 3, 7, 15, 1, 1, "APP", "T", OBJ, sql("alter table t add (c3 number)")));
        add(commit(2, 3, 7, 0));
        List<Message> out = build(0);
        assertEquals(3, out.size());
        assertTrue(out.get(1).json().contains("\"table\":\"T\""));
    }
}
