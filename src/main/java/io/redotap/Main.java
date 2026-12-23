package io.redotap;

import io.redotap.cli.DictCommand;
import io.redotap.cli.Outcome;
import io.redotap.cli.RecordsCommand;
import io.redotap.cli.TxnsCommand;
import io.redotap.common.RedoFormatException;
import io.redotap.common.Scn;
import io.redotap.reader.RedoFile;
import io.redotap.reader.RedoFileHeader;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.function.Function;

/** 진입점. */
public final class Main {

    private static final String PASSWORD_ENV = "REDOTAP_DB_PASSWORD";

    private Main() {
    }

    public static void main(String[] args) {
        int code = run(args, System.out, System.err);
        System.out.flush();
        System.exit(code);
    }

    static int run(String[] args, PrintStream out, PrintStream err) {
        return run(args, out, err, System::getenv);
    }

    /** env 는 환경 변수 조회. 없는 이름에는 NULL 을 돌려준다. */
    static int run(String[] args, PrintStream out, PrintStream err, Function<String, String> env) {
        if (args.length == 0) {
            // 버전은 jar 매니페스트에만 있어 클래스 디렉토리에서 실행하면 null 이다.
            String version = Main.class.getPackage().getImplementationVersion();
            out.println("redotap " + (version == null ? "(unknown version)" : version));
            return Outcome.EXIT_OK;
        }
        if (args[0].equals("dict")) {
            return runDict(args, out, err, env);
        }
        if (args.length != 2 || !(args[0].equals("header") || args[0].equals("scan") || args[0].equals("records")
                || args[0].equals("txns"))) {
            return usage(err);
        }
        try (RedoFile file = RedoFile.open(Path.of(args[1]))) {
            printHeader(file, out);
            if (args[0].equals("scan")) {
                return printScan(file, out);
            }
            if (args[0].equals("records")) {
                return RecordsCommand.run(file, args[1], out, err);
            }
            if (args[0].equals("txns")) {
                return TxnsCommand.run(file, args[1], out, err);
            }
            return Outcome.EXIT_OK;
        } catch (IOException e) {
            err.println("error: cannot read " + args[1] + ": " + e);
            return Outcome.EXIT_ERROR;
        } catch (RedoFormatException e) {
            err.println("error: " + args[1] + ": " + e.getMessage());
            return Outcome.EXIT_ERROR;
        }
    }

    private static int usage(PrintStream err) {
        err.println("usage: redotap header <redo file>   print the file header");
        err.println("       redotap scan <redo file>     print the header and validate data blocks");
        err.println("       redotap records <redo file>  print the header and record statistics");
        err.println("       redotap txns <redo file>     print the header and assembled transactions");
        err.println("       redotap dict <jdbc url> <db user> <owner>[,<owner>...] [scn]");
        err.println("                                    print the dictionary (password from " + PASSWORD_ENV + ")");
        return Outcome.EXIT_USAGE;
    }

    private static int runDict(String[] args, PrintStream out, PrintStream err, Function<String, String> env) {
        if (args.length != 4 && args.length != 5) {
            return usage(err);
        }
        List<String> owners = new ArrayList<>(new LinkedHashSet<>(List.of(args[3].split(","))));
        owners.removeIf(String::isEmpty);
        if (owners.isEmpty()) {
            return usage(err);
        }
        Long scn = null;
        if (args.length == 5) {
            try {
                scn = Long.parseLong(args[4]);
            } catch (NumberFormatException e) {
                return usage(err);
            }
        }
        String password = env.apply(PASSWORD_ENV);
        if (password == null || password.isEmpty()) {
            err.println("error: " + PASSWORD_ENV + " is not set");
            return Outcome.EXIT_USAGE;
        }
        return DictCommand.run(args[1], args[2], password, owners, scn, out, err);
    }

    private static void printHeader(RedoFile file, PrintStream out) {
        RedoFileHeader h = file.header();
        out.println("file            " + file.path());
        out.println("block_size      " + h.blockSize());
        out.println("block_count     " + h.blockCount());
        out.println("byte_order      " + h.byteOrder());
        out.println("version         " + String.format("0x%08x (major %d)", h.version(), h.majorVersion()));
        out.println("db_name         " + h.dbName());
        out.println("dbid            " + h.dbId());
        out.println("thread          " + h.thread());
        out.println("sequence        " + h.sequence());
        out.println("first_scn       " + Scn.toString(h.firstScn()));
        out.println("next_scn        " + Scn.toString(h.nextScn()));
        out.println("used_blocks     " + (h.usedBlocksKnown() ? Long.toString(h.usedBlocks()) : "unknown"));
        out.println("description     " + h.description());
        out.println("resetlogs?      " + h.resetlogsCandidate());
        out.println("activation?     " + h.activationCandidate());
    }

    private static int printScan(RedoFile file, PrintStream out) throws IOException {
        RedoFile.ScanResult r = file.scan();
        out.println("valid_blocks    " + r.validBlocks());
        out.println("stop_block      " + r.stopBlock() + " of " + r.limitBlock());
        return Outcome.print("scan            ", file.header(), r.stopStatus(), r.shortRead(), out);
    }
}
