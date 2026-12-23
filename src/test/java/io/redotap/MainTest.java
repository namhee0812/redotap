package io.redotap;

import static io.redotap.testutil.RedoFileBuilder.FIRST_SCN;
import static io.redotap.testutil.RedoFileBuilder.concat;
import static io.redotap.testutil.RedoFileBuilder.lwnRecord;
import static io.redotap.testutil.TxRedo.begin;
import static io.redotap.testutil.TxRedo.commit;
import static io.redotap.testutil.TxRedo.row;
import static io.redotap.testutil.TxRedo.undo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.redotap.testutil.RedoFileBuilder;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MainTest {

    @TempDir
    Path dir;

    /** 레코드 하나를 블록 하나짜리 묶음으로 더한다. */
    private static void lwn(RedoFileBuilder b, long scn, byte[]... vectors) {
        b.startBlock().add(lwnRecord(scn, 1, 1, 1, 1, scn, concat(vectors)));
    }

    @Test
    void txnsPrintsTransactions() throws Exception {
        long s = FIRST_SCN;
        RedoFileBuilder b = new RedoFileBuilder();
        lwn(b, s + 1, begin(2, 3, 7));
        lwn(b, s + 2, begin(4, 5, 9));
        lwn(b, s + 3, undo(2, 3, 7, 600, 1), row(11, 1, 3));
        lwn(b, s + 4, undo(2, 3, 7, 500, 1), row(2, 1, 1));
        lwn(b, s + 5, undo(2, 3, 7, 500, 1), row(5, 1, 1));
        lwn(b, s + 6, undo(2, 3, 7, 500, 1), row(3, 1, 1));
        lwn(b, s + 7, undo(4, 5, 9, 500, 1), row(2, 1, 1));
        lwn(b, s + 8, commit(4, 5, 9, 0x04));
        lwn(b, s + 9, commit(2, 3, 7, 0));
        Path path = b.write(dir.resolve("redo"), s + 100);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(new String[] {"txns", path.toString()}, new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));

        List<String> lines = out.toString(StandardCharsets.UTF_8).lines().toList();
        assertEquals("", err.toString(StandardCharsets.UTF_8));
        assertEquals(0, code);
        assertEquals(List.of(
                "T 4.5.9 R " + (s + 2) + " " + (s + 8) + " 1",
                "T 2.3.7 C " + (s + 1) + " " + (s + 9) + " 4",
                "D 2.3.7 500 1 1 1",
                "D 2.3.7 600 3 0 0"),
                lines.stream().filter(l -> l.startsWith("T ") || l.startsWith("D ")).toList());
        assertTrue(lines.contains(String.format("%-16s %s", "tx_committed", 1)));
        assertEquals("txns             complete", lines.get(lines.size() - 1));
    }

    @Test
    void dictRequiresPassword() {
        for (String password : new String[] {null, ""}) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ByteArrayOutputStream err = new ByteArrayOutputStream();
            int code = Main.run(new String[] {"dict", "jdbc:oracle:thin:@//localhost:1/none", "u", "OWNER"},
                    new PrintStream(out, true, StandardCharsets.UTF_8),
                    new PrintStream(err, true, StandardCharsets.UTF_8), name -> password);

            assertEquals(2, code);
            assertEquals("", out.toString(StandardCharsets.UTF_8));
            assertEquals(List.of("error: REDOTAP_DB_PASSWORD is not set"),
                    err.toString(StandardCharsets.UTF_8).lines().toList());
        }
    }

    @Test
    void dictRejectsWrongArgumentCount() {
        List<String[]> cases = List.of(
                new String[] {"dict", "url", "user"},
                new String[] {"dict", "url", "user", "OWNER", "1", "extra"});
        for (String[] args : cases) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ByteArrayOutputStream err = new ByteArrayOutputStream();
            int code = Main.run(args, new PrintStream(out, true, StandardCharsets.UTF_8),
                    new PrintStream(err, true, StandardCharsets.UTF_8), name -> "secret");

            assertEquals(2, code);
            assertTrue(err.toString(StandardCharsets.UTF_8).startsWith("usage: redotap header"));
        }
    }

    @Test
    void rowsRequiresPassword() {
        for (String password : new String[] {null, ""}) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ByteArrayOutputStream err = new ByteArrayOutputStream();
            int code = Main.run(new String[] {"rows", "redo", "jdbc:oracle:thin:@//localhost:1/none", "u", "OWNER"},
                    new PrintStream(out, true, StandardCharsets.UTF_8),
                    new PrintStream(err, true, StandardCharsets.UTF_8), name -> password);

            assertEquals(2, code);
            assertEquals("", out.toString(StandardCharsets.UTF_8));
            assertEquals(List.of("error: REDOTAP_DB_PASSWORD is not set"),
                    err.toString(StandardCharsets.UTF_8).lines().toList());
        }
    }

    @Test
    void rowsRejectsWrongArgumentCount() {
        List<String[]> cases = List.of(
                new String[] {"rows", "redo", "url", "user"},
                new String[] {"rows", "redo", "url", "user", "OWNER", "1", "extra"});
        for (String[] args : cases) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ByteArrayOutputStream err = new ByteArrayOutputStream();
            int code = Main.run(args, new PrintStream(out, true, StandardCharsets.UTF_8),
                    new PrintStream(err, true, StandardCharsets.UTF_8), name -> "secret");

            assertEquals(2, code);
            assertTrue(err.toString(StandardCharsets.UTF_8).startsWith("usage: redotap header"));
        }
    }
}
