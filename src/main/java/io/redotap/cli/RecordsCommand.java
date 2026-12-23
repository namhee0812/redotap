package io.redotap.cli;

import io.redotap.parser.RecordStats;
import io.redotap.reader.RedoFile;
import java.io.IOException;
import java.io.PrintStream;

/** records 명령. 레코드 통계를 출력한다. */
public final class RecordsCommand {

    private RecordsCommand() {
    }

    /** 헤더 출력 뒤의 본문을 실행하고 종료 코드를 돌려준다. */
    public static int run(RedoFile file, String name, PrintStream out, PrintStream err) throws IOException {
        RecordStats stats = new RecordStats(file.header());
        return LwnPass.run(file, name, "records          ", stats::add, stats::print, out, err);
    }
}
