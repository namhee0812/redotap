package io.redotap.cli;

import io.redotap.common.RedoFormatException;
import io.redotap.parser.Lwn;
import io.redotap.parser.LwnReader;
import io.redotap.reader.BlockCursor;
import io.redotap.reader.RedoFile;
import java.io.IOException;
import java.io.PrintStream;
import java.util.function.Consumer;

/** 파일의 묶음을 끝까지 읽고 통계와 결과 줄을 출력한다. */
final class LwnPass {

    /** 묶음 하나를 받는 쪽. */
    interface Sink {
        void accept(Lwn lwn) throws RedoFormatException;
    }

    private LwnPass() {
    }

    /**
     * @param name 오류에 적을 파일 이름
     * @param label 결과 줄의 머리
     * @param stats 통계를 출력하는 쪽. 형식 오류로 멈춰도 부른다
     * @return 종료 코드
     */
    static int run(RedoFile file, String name, String label, Sink sink, Consumer<PrintStream> stats, PrintStream out,
            PrintStream err) throws IOException {
        BlockCursor cursor = file.cursor(RedoFile.FIRST_DATA_BLOCK);
        LwnReader reader = new LwnReader(cursor);
        try {
            for (Lwn lwn = reader.next(); lwn != null; lwn = reader.next()) {
                sink.accept(lwn);
            }
        } catch (RedoFormatException e) {
            stats.accept(out);
            out.flush();
            err.println("error: " + name + ": " + e.getMessage());
            return Outcome.EXIT_ERROR;
        }
        stats.accept(out);
        out.println("partial_lwn      " + (reader.partial() ? "yes" : "no"));
        out.println("next_lwn_block   " + reader.nextLwnBlock());
        out.println("stop_block       " + cursor.nextBlock() + " of " + cursor.limitBlock());
        return Outcome.print(label, file.header(), cursor.stopStatus(), cursor.shortRead(), out);
    }
}
