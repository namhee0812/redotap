package io.redotap.parser;

import io.redotap.common.RedoFormatException;
import io.redotap.common.Scn;
import io.redotap.reader.RedoFileHeader;
import java.io.PrintStream;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** redo 파일 하나의 묶음, 레코드, 변경 벡터 통계. */
public final class RecordStats {

    private final int majorVersion;
    private final long firstScn;
    private final long nextScn;

    private long lwnCount;
    private long lwnMaxBlocks;
    private long lwnMaxRecords;
    private long lwnScnBackward;
    private long lwnScnOutside;
    private long lwnReordered;
    private long previousLwnScn;

    private long recordCount;
    private long recordValid;
    private long recordMoved;
    private long recordScnMin;
    private long recordScnMax;
    private long recordMaxLength;

    private long vectorCount;
    private long vectorEncrypted;

    private final Map<Integer, Long> vldCounts = new TreeMap<>();
    private final Map<Integer, Long> opCounts = new TreeMap<>();

    private final Map<Integer, InvalidStats> invalidByVld = new TreeMap<>();

    /** 유효 표시가 없는 레코드를 VLD 값별로 센 것. */
    private static final class InvalidStats {
        private int minLength = Integer.MAX_VALUE;
        private int maxLength;
        private long body;
        private long parsed;
        private long failed;
        private final Map<Integer, Long> opCounts = new TreeMap<>();
    }

    public RecordStats(RedoFileHeader header) {
        this.majorVersion = header.majorVersion();
        this.firstScn = header.firstScn();
        this.nextScn = header.nextScn();
    }

    /** 묶음 하나를 더한다. 예외가 나면 그 묶음의 앞부분은 통계에 남는다. */
    public void add(Lwn lwn) throws RedoFormatException {
        long scn = lwn.scn();
        if (lwnCount > 0 && Long.compareUnsigned(scn, previousLwnScn) < 0) {
            lwnScnBackward++;
        }
        if (Long.compareUnsigned(scn, firstScn) < 0 || (!Scn.isNone(nextScn) && Long.compareUnsigned(scn, nextScn) > 0)) {
            lwnScnOutside++;
        }
        previousLwnScn = scn;
        lwnCount++;
        lwnMaxBlocks = Math.max(lwnMaxBlocks, lwn.endBlock() - lwn.startBlock());
        lwnMaxRecords = Math.max(lwnMaxRecords, lwn.records().size());

        RedoRecord previous = null;
        boolean reordered = false;
        for (RedoRecord record : lwn.records()) {
            if (previous != null && before(record, previous)) {
                recordMoved++;
                if (!reordered) {
                    reordered = true;
                    lwnReordered++;
                }
            }
            previous = record;
            addRecord(record);
        }
    }

    private void addRecord(RedoRecord record) throws RedoFormatException {
        recordCount++;
        recordMaxLength = Math.max(recordMaxLength, record.length());
        vldCounts.merge(record.vld(), 1L, Long::sum);
        if (!record.valid()) {
            addInvalid(record);
            return;
        }
        long scn = record.scn();
        if (recordValid == 0 || Long.compareUnsigned(scn, recordScnMin) < 0) {
            recordScnMin = scn;
        }
        if (recordValid == 0 || Long.compareUnsigned(scn, recordScnMax) > 0) {
            recordScnMax = scn;
        }
        recordValid++;

        for (ChangeVector vector : ChangeVector.parseAll(record, majorVersion)) {
            vectorCount++;
            if (vector.encrypted()) {
                vectorEncrypted++;
            }
            opCounts.merge(vector.opCode(), 1L, Long::sum);
        }
    }

    private void addInvalid(RedoRecord record) {
        InvalidStats inv = invalidByVld.computeIfAbsent(record.vld(), k -> new InvalidStats());
        inv.minLength = Math.min(inv.minLength, record.length());
        inv.maxLength = Math.max(inv.maxLength, record.length());
        if (record.length() <= record.headerSize()) {
            return;
        }
        inv.body++;
        try {
            List<ChangeVector> vectors = ChangeVector.parseUnchecked(record, majorVersion);
            if (!vectors.isEmpty()) {
                inv.parsed++;
            }
            for (ChangeVector vector : vectors) {
                inv.opCounts.merge(vector.opCode(), 1L, Long::sum);
            }
        } catch (RedoFormatException e) {
            inv.failed++;
        }
    }

    /** a 가 파일에서 b 보다 앞에 있는지. */
    private static boolean before(RedoRecord a, RedoRecord b) {
        return a.block() < b.block() || (a.block() == b.block() && a.blockOffset() < b.blockOffset());
    }

    public void print(PrintStream out) {
        row(out, "lwn_count", lwnCount);
        row(out, "lwn_max_blocks", lwnMaxBlocks);
        row(out, "lwn_max_records", lwnMaxRecords);
        row(out, "lwn_scn_backward", lwnScnBackward);
        row(out, "lwn_scn_outside", lwnScnOutside);
        row(out, "lwn_reordered", lwnReordered);
        row(out, "record_count", recordCount);
        row(out, "record_valid", recordValid);
        row(out, "record_moved", recordMoved);
        row(out, "record_scn_min", recordValid == 0 ? "none" : Scn.toString(recordScnMin));
        row(out, "record_scn_max", recordValid == 0 ? "none" : Scn.toString(recordScnMax));
        row(out, "record_max_len", recordMaxLength);
        row(out, "vector_count", vectorCount);
        row(out, "vector_encrypted", vectorEncrypted);
        vldCounts.forEach((vld, count) -> row(out, String.format("vld 0x%02x", vld), count));
        opCounts.forEach((op, count) -> row(out, "op " + (op >> 8) + "." + (op & 0xFF), count));
        invalidByVld.forEach((vld, inv) -> {
            String prefix = String.format("inv 0x%02x ", vld);
            row(out, prefix + "len", inv.minLength + ".." + inv.maxLength);
            row(out, prefix + "body", inv.body);
            row(out, prefix + "parsed", inv.parsed);
            row(out, prefix + "failed", inv.failed);
            inv.opCounts.forEach((op, count) -> row(out, prefix + "op " + OpCodes.toString(op), count));
        });
    }

    // 16칸짜리 키도 값과 붙지 않게 한 칸을 더 띄운다.
    private static void row(PrintStream out, String key, Object value) {
        out.println(String.format("%-16s %s", key, value));
    }
}
