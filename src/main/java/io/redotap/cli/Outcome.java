package io.redotap.cli;

import io.redotap.reader.BlockStatus;
import io.redotap.reader.RedoFileHeader;
import java.io.PrintStream;

/** 종료 코드와 블록 읽기 결과 줄. */
public final class Outcome {

    public static final int EXIT_OK = 0;
    public static final int EXIT_ERROR = 1;
    public static final int EXIT_USAGE = 2;

    private Outcome() {
    }

    /** 블록 읽기가 끝난 상태를 label 줄로 출력하고 종료 코드를 정한다. stopStatus 는 NULL 허용. */
    public static int print(String label, RedoFileHeader header, BlockStatus stopStatus, boolean shortRead,
            PrintStream out) {
        if (stopStatus == null && !shortRead) {
            out.println(label + "complete");
            return EXIT_OK;
        }
        out.println(label + "stopped: " + (shortRead ? "FILE_TOO_SHORT" : stopStatus));
        // 쓰는 중인 온라인 로그는 아직 안 쓰인 블록에서 멈추는 것이 정상이다.
        boolean expectedStop = !header.usedBlocksKnown() && !shortRead && stopStatus == BlockStatus.NOT_WRITTEN;
        return expectedStop ? EXIT_OK : EXIT_ERROR;
    }
}
