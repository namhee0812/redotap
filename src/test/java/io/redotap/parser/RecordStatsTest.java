package io.redotap.parser;

import static io.redotap.testutil.RedoFileBuilder.FIRST_SCN;
import static io.redotap.testutil.RedoFileBuilder.concat;
import static io.redotap.testutil.RedoFileBuilder.lwnRecord;
import static io.redotap.testutil.RedoFileBuilder.record;
import static io.redotap.testutil.RedoFileBuilder.vector;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.redotap.reader.RedoFile;
import io.redotap.testutil.RedoFileBuilder;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RecordStatsTest {

    @TempDir
    Path dir;

    private static byte[] op(int layer, int code, int typ) {
        return vector(32, layer, code, 1, 4, 5, 0, typ, new byte[4]);
    }

    private static String line(String key, Object value) {
        return String.format("%-16s %s", key, value);
    }

    @Test
    void countsLwnsRecordsAndVectors() throws Exception {
        long s = FIRST_SCN;
        Path path = new RedoFileBuilder()
                .add(lwnRecord(s + 10, 1, 1, 1, 1, s + 10, op(5, 2, 0)))
                .add(record(0x01, s + 5, 1, concat(op(11, 2, 0), op(5, 1, 0))))
                .add(record(0x00, s + 1, 1, new byte[8]))
                .startBlock()
                .add(lwnRecord(s + 20, 1, 1, 1, 1, s + 20, op(5, 1, 0x80)))
                .add(record(0x01, s + 21, 1, op(11, 2, 0)))
                .write(dir.resolve("redo"), s + 100);

        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (RedoFile file = RedoFile.open(path)) {
            LwnReader reader = new LwnReader(file.cursor(RedoFile.FIRST_DATA_BLOCK));
            RecordStats stats = new RecordStats(file.header());
            for (Lwn lwn = reader.next(); lwn != null; lwn = reader.next()) {
                stats.add(lwn);
            }
            stats.print(new PrintStream(bytes, true, StandardCharsets.UTF_8));
        }

        assertEquals(List.of(
                line("lwn_count", 2),
                line("lwn_max_blocks", 1),
                line("lwn_max_records", 3),
                line("lwn_scn_backward", 0),
                line("lwn_scn_outside", 0),
                line("lwn_reordered", 1),
                line("record_count", 5),
                line("record_valid", 4),
                line("record_moved", 2),
                line("record_scn_min", s + 5),
                line("record_scn_max", s + 21),
                line("record_max_len", 68 + 40),
                line("vector_count", 5),
                line("vector_encrypted", 1),
                line("vld 0x00", 1),
                line("vld 0x01", 2),
                line("vld 0x05", 2),
                line("op 5.1", 2),
                line("op 5.2", 1),
                line("op 11.2", 2),
                line("inv 0x00 len", "32..32"),
                line("inv 0x00 body", 1),
                line("inv 0x00 parsed", 0),
                line("inv 0x00 failed", 1)),
                bytes.toString(StandardCharsets.UTF_8).lines().toList());
    }

    @Test
    void surveysInvalidRecordsByVld() throws Exception {
        long s = FIRST_SCN;
        Path path = new RedoFileBuilder()
                .add(lwnRecord(s + 10, 1, 1, 1, 1, s + 10, new byte[0]))
                .add(record(0x02, s + 11, 1, new byte[0]))
                .add(record(0x02, s + 12, 1, concat(op(11, 2, 0), op(5, 4, 0))))
                .add(record(0x02, s + 13, 1, new byte[8]))
                .add(record(0x02, s + 14, 1, op(5, 4, 0)))
                .write(dir.resolve("redo"), s + 100);

        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (RedoFile file = RedoFile.open(path)) {
            LwnReader reader = new LwnReader(file.cursor(RedoFile.FIRST_DATA_BLOCK));
            RecordStats stats = new RecordStats(file.header());
            for (Lwn lwn = reader.next(); lwn != null; lwn = reader.next()) {
                stats.add(lwn);
            }
            stats.print(new PrintStream(bytes, true, StandardCharsets.UTF_8));
        }

        assertEquals(List.of(
                line("inv 0x02 len", "24..104"),
                line("inv 0x02 body", 3),
                line("inv 0x02 parsed", 2),
                line("inv 0x02 failed", 1),
                line("inv 0x02 op 5.4", 2),
                line("inv 0x02 op 11.2", 1)),
                bytes.toString(StandardCharsets.UTF_8).lines().filter(l -> l.startsWith("inv ")).toList());
    }
}
