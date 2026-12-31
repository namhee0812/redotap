package io.redotap;

import io.redotap.cli.DictCommand;
import io.redotap.cli.Outcome;
import io.redotap.cli.RecordsCommand;
import io.redotap.cli.EventsCommand;
import io.redotap.stream.ActiveLock;
import io.redotap.stream.Checkpoint;
import io.redotap.stream.TableCheckpointStore;
import io.redotap.stream.MessageSource;
import io.redotap.stream.DbDictionarySource;
import io.redotap.stream.DbLogFinder;
import io.redotap.stream.GroupSource;
import io.redotap.stream.PrefixLog;
import io.redotap.stream.SharedReader;
import io.redotap.stream.RedoLogSource;
import io.redotap.dict.DictionaryLoader;
import java.sql.Connection;
import java.sql.DriverManager;
import io.redotap.stream.StreamServer;
import java.net.ServerSocket;
import io.redotap.cli.RowsCommand;
import io.redotap.cli.ServeConfig;
import io.redotap.cli.TxnsCommand;
import io.redotap.common.RedoFormatException;
import io.redotap.common.Scn;
import io.redotap.output.TableFilter;
import io.redotap.reader.AsmAccess;
import io.redotap.reader.RedoFile;
import io.redotap.reader.RedoFileHeader;
import io.redotap.txn.TxSwap;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.SQLException;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.List;
import java.util.function.Function;

/** 진입점. */
public final class Main {

    private static final String PASSWORD_ENV = ServeConfig.PASSWORD_ENV;
    private static final String ASM_URL_ENV = "REDOTAP_ASM_URL";
    private static final String ASM_USER_ENV = "REDOTAP_ASM_USER";
    /** 내리는 기준을 설정하지 않았을 때 힙 상한을 이 값으로 나눠 쓴다. */
    private static final int SWAP_DIVISOR = 2;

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
        if (args[0].equals("serve")) {
            return runServe(args, err, env);
        }
        if (args[0].equals("rows") || args[0].equals("events")) {
            return runRows(args, out, err, env);
        }
        if (args.length != 2 || !(args[0].equals("header") || args[0].equals("scan") || args[0].equals("records")
                || args[0].equals("txns"))) {
            return usage(err);
        }
        return withRedoFile(args[1], out, err, env, file -> {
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
        });
    }

    private interface FileBody {
        int run(RedoFile file) throws IOException, RedoFormatException;
    }

    /** redo 파일을 열어 헤더를 출력한 뒤 body 를 실행한다. */
    private static int withRedoFile(String path, PrintStream out, PrintStream err, Function<String, String> env,
            FileBody body) {
        AsmAccess asm = null;
        if (AsmAccess.isAsmName(path)) {
            String url = env.apply(ASM_URL_ENV);
            String user = env.apply(ASM_USER_ENV);
            String password = env.apply(ServeConfig.ASM_PASSWORD_ENV);
            if (url == null || user == null || password == null) {
                err.println("error: " + path + " is in ASM: set " + ASM_URL_ENV + ", " + ASM_USER_ENV + " and "
                        + ServeConfig.ASM_PASSWORD_ENV);
                return Outcome.EXIT_USAGE;
            }
            asm = new AsmAccess(url, user, password);
        }
        try (AsmAccess closing = asm; RedoFile file = asm == null ? RedoFile.open(Path.of(path)) : RedoFile.open(asm.open(path))) {
            printHeader(file, out);
            return body.run(file);
        } catch (IOException e) {
            out.flush();
            err.println("error: cannot read " + path + ": " + e);
            return Outcome.EXIT_ERROR;
        } catch (RedoFormatException e) {
            out.flush();
            err.println("error: " + path + ": " + e.getMessage());
            return Outcome.EXIT_ERROR;
        }
    }

    /** 여러 스레드의 redo 파일을 열어 헤더를 차례로 출력한 뒤 합쳐 읽는다. 파일 시스템의 파일만 받는다. */
    private static int mergedEvents(EventsCommand events, String[] paths, PrintStream out, PrintStream err) {
        List<RedoFile> files = new ArrayList<>();
        try {
            for (String path : paths) {
                if (AsmAccess.isAsmName(path)) {
                    err.println("error: " + path + " is in ASM: merged reading takes files only");
                    return Outcome.EXIT_USAGE;
                }
                RedoFile file = RedoFile.open(Path.of(path));
                files.add(file);
                printHeader(file, out);
            }
            return events.runMerged(files, out, err);
        } catch (IOException e) {
            out.flush();
            err.println("error: cannot read " + String.join(",", paths) + ": " + e);
            return Outcome.EXIT_ERROR;
        } catch (RedoFormatException e) {
            out.flush();
            err.println("error: " + e.getMessage());
            return Outcome.EXIT_ERROR;
        } finally {
            for (RedoFile file : files) {
                try {
                    file.close();
                } catch (IOException e) {
                    // 읽기만 한 파일이라 닫다가 난 오류는 결과에 영향이 없다.
                }
            }
        }
    }

    private static int usage(PrintStream err) {
        err.println("usage: redotap header <redo file>   print the file header");
        err.println("       redotap scan <redo file>     print the header and validate data blocks");
        err.println("       redotap records <redo file>  print the header and record statistics");
        err.println("       redotap txns <redo file>     print the header and assembled transactions");
        err.println("       redotap dict <jdbc url> <db user> <owner>[,<owner>...] [scn]");
        err.println("                                    print the dictionary (password from " + PASSWORD_ENV + ")");
        err.println("       redotap rows <redo file> <jdbc url> <db user> <owner>[,<owner>...] [scn]");
        err.println("                                    print committed row changes (password from " + PASSWORD_ENV + ")");
        err.println("       redotap events <redo file>[,<redo file>...] <jdbc url> <db user> <owner|owner.table>[,...] [scn]");
        err.println("                                    print committed transactions as stream messages");
        err.println("       redotap serve <config file>  serve stream messages as the config file says");
        err.println("a redo file whose name starts with + is read from ASM: set " + ASM_URL_ENV + ", " + ASM_USER_ENV
                + " and " + ServeConfig.ASM_PASSWORD_ENV);
        return Outcome.EXIT_USAGE;
    }

    /** DB 를 읽는 명령의 접속 인자. */
    private record DbArgs(String url, String user, String password, List<String> owners, List<String> tables, Long scn) {
        TableFilter filter() {
            return new TableFilter(owners, tables);
        }
    }

    /**
     * args 의 from 번째부터 jdbc url, 사용자, 소유자 목록, (선택) scn 을 읽고 비밀번호를 환경 변수에서 읽는다.
     * 잘못됐으면 오류를 출력하고 NULL. 이때 종료 코드는 EXIT_USAGE 다.
     */
    private static DbArgs dbArgs(String[] args, int from, PrintStream err, Function<String, String> env) {
        if (args.length != from + 3 && args.length != from + 4) {
            usage(err);
            return null;
        }
        // 점이 든 항목은 "소유자.테이블" 이다. 하나라도 있으면 그 테이블들만 고른다.
        List<String> owners = new ArrayList<>();
        List<String> tables = new ArrayList<>();
        for (String item : new LinkedHashSet<>(List.of(args[from + 2].split(",")))) {
            int dot = item.indexOf('.');
            String owner = dot < 0 ? item : item.substring(0, dot);
            if (dot >= 0) {
                tables.add(item);
            }
            if (!owner.isEmpty() && !owners.contains(owner)) {
                owners.add(owner);
            }
        }
        if (owners.isEmpty()) {
            usage(err);
            return null;
        }
        Long scn = null;
        if (args.length == from + 4) {
            try {
                scn = Long.parseLong(args[from + 3]);
            } catch (NumberFormatException e) {
                usage(err);
                return null;
            }
        }
        String password = env.apply(PASSWORD_ENV);
        if (password == null || password.isEmpty()) {
            err.println("error: " + PASSWORD_ENV + " is not set");
            return null;
        }
        return new DbArgs(args[from], args[from + 1], password, owners, tables, scn);
    }

    private static int runDict(String[] args, PrintStream out, PrintStream err, Function<String, String> env) {
        DbArgs db = dbArgs(args, 1, err, env);
        if (db == null) {
            return Outcome.EXIT_USAGE;
        }
        return DictCommand.run(db.url(), db.user(), db.password(), db.owners(), db.scn(), out, err);
    }

    /** 스트림 서버를 띄운다. 죽일 때까지 돌아오지 않는다. */
    private static int runServe(String[] args, PrintStream err, Function<String, String> env) {
        if (args.length != 2) {
            return usage(err);
        }
        ServeConfig config;
        try {
            config = ServeConfig.load(Path.of(args[1]), env);
        } catch (IOException e) {
            err.println("error: cannot read " + args[1] + ": " + e);
            return Outcome.EXIT_ERROR;
        } catch (ServeConfig.InvalidConfigException e) {
            err.println("error: " + e.getMessage());
            return Outcome.EXIT_USAGE;
        }
        try {
            // 최소 보충 로깅이 없으면 여러 조각으로 기록된 행을 묶을 수 없다.
            try (Connection conn = DriverManager.getConnection(config.dbUrl(), config.dbUser(), config.dbPassword())) {
                String logging = DictionaryLoader.minimalSupplementalLogging(conn);
                if (logging.equals("NO")) {
                    err.println("error: minimal supplemental logging is off (ALTER DATABASE ADD SUPPLEMENTAL LOG DATA)");
                    return Outcome.EXIT_ERROR;
                }
            }
            if (config.asmUrl() != null) {
                try (AsmAccess asm = new AsmAccess(config.asmUrl(), config.asmUser(), config.asmPassword())) {
                    asm.check();
                } catch (SQLException e) {
                    err.println("error: cannot connect to ASM as " + config.asmUser() + ": " + e.getMessage().strip());
                    return Outcome.EXIT_ERROR;
                }
            } else if (finder(config).asmMembers() > 0) {
                err.println("error: online logs are in ASM and asm.url is not set");
                return Outcome.EXIT_ERROR;
            }
            List<Integer> redoThreads = finder(config).threads();
            if (redoThreads.size() > 1) {
                if (!config.groups().isEmpty()) {
                    err.println("error: the database has redo threads " + redoThreads + " and table groups are not supported with more than one");
                    return Outcome.EXIT_ERROR;
                }
                err.println("redo threads " + redoThreads + " are read and merged in SCN order");
            }
            boolean inTable = config.checkpointStore().equals("table");
            if (config.checkpointStore().equals("auto")) {
                try (Connection conn = DriverManager.getConnection(config.dbUrl(), config.dbUser(), config.dbPassword());
                        Statement st = conn.createStatement();
                        ResultSet rs = st.executeQuery("SELECT VALUE FROM V$PARAMETER WHERE NAME = 'cluster_database'")) {
                    inTable = rs.next() && "TRUE".equalsIgnoreCase(rs.getString(1));
                } catch (SQLException e) {
                    err.println("error: cannot tell whether the database is a cluster (" + e.getMessage().strip()
                            + "), set checkpoint.store to file or table");
                    return Outcome.EXIT_ERROR;
                }
            }
            if (inTable) {
                try {
                    tableStore(config, config.checkpointFile(), null).check();
                } catch (SQLException e) {
                    err.println("error: checkpoint table " + config.checkpointTable() + " cannot be read as " + config.dbUser()
                            + " (" + e.getMessage().strip() + "). Create it with checkpoint-table.sql"
                            + (config.checkpointStore().equals("auto")
                                    ? ", or set checkpoint.store=file to keep the checkpoint in a file of this host" : ""));
                    return Outcome.EXIT_ERROR;
                }
                err.println("checkpoint is kept in table " + config.checkpointTable() + ", row "
                        + config.checkpointFile().getFileName());
            }
            // 같은 상태를 쓰는 다른 실행이 일하고 있으면 여기서 기다린다. 상태는 잠금을 잡은 뒤에 읽는다.
            ActiveLock lock = null;
            if (inTable) {
                lock = new ActiveLock(config.dbUrl(), config.dbUser(), config.dbPassword(), config.checkpointTable(),
                        config.checkpointFile().getFileName().toString(), advertised(config), err);
                try {
                    lock.acquire();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return Outcome.EXIT_ERROR;
                }
                lock.watch(() -> {
                    err.println("error: this redotap does not hold the lock any more, stopping");
                    Runtime.getRuntime().halt(Outcome.EXIT_ERROR);
                });
            }
            // 실행 스크립트를 거치지 않고 띄우면 두 값이 다를 수 있다.
            long heap = Runtime.getRuntime().maxMemory();
            long swapBytes = config.memorySwapMb() > 0 ? (long) config.memorySwapMb() << 20 : heap / SWAP_DIVISOR;
            err.println("heap limit " + (heap >> 20) + " MB, memory.max " + config.memoryMaxMb()
                    + " MB, transactions move to " + config.swapPath() + " above " + (swapBytes >> 20) + " MB");
            List<StreamServer.Channel> channels = new ArrayList<>();
            if (config.groups().isEmpty()) {
                channels.add(channel(config, null, config.tables(), config.checkpointFile(), inTable, lock,
                        new TxSwap(config.swapPath(), swapBytes), err));
            } else {
                int cores = Runtime.getRuntime().availableProcessors();
                if (config.groupsMax() > cores) {
                    err.println("groups.max " + config.groupsMax() + " is above the " + cores + " processors of this host");
                }
                // 내리는 기준의 절반은 같이 읽는 쪽이, 나머지는 따라잡느라 따로 읽는 그룹들이 나눠 쓴다.
                long each = swapBytes / 2 / config.groups().size();
                Map<String, TableFilter> filters = new LinkedHashMap<>();
                for (ServeConfig.Group group : config.groups()) {
                    List<String> tables = new ArrayList<>(group.tables());
                    if (config.heartbeatTable() != null) {
                        tables.add(config.heartbeatTable());
                    }
                    filters.put(group.name(), new TableFilter(config.owners(), tables).without(checkpointTable(config)));
                }
                Path file = config.checkpointFile();
                SharedReader shared = new SharedReader(
                        finder(config),
                        new DbDictionarySource(config.dbUrl(), config.dbUser(), config.dbPassword(), config.owners()),
                        checkpoint(config, file.resolveSibling(file.getFileName() + ".shared"), inTable, lock), config.owners(), filters,
                        new PrefixLog(err, "shared reader: "), config.pollIntervalMillis(),
                        new TxSwap(config.swapPath(), swapBytes / 2), (long) config.queueMaxMb() << 20);
                for (ServeConfig.Group group : config.groups()) {
                    Path checkpointFile = file.resolveSibling(file.getFileName() + "-" + group.name());
                    TableFilter filter = filters.get(group.name());
                    err.println("group " + group.name() + ": " + filter.tables().size() + " tables, checkpoint " + checkpointFile);
                    PrintStream log = new PrefixLog(err, "group " + group.name() + ": ");
                    Checkpoint checkpoint = checkpoint(config, checkpointFile, inTable, lock);
                    RedoLogSource own = new RedoLogSource(
                            finder(config),
                            new DbDictionarySource(config.dbUrl(), config.dbUser(), config.dbPassword(), config.owners()),
                            checkpoint, filter, log, config.pollIntervalMillis(),
                            new TxSwap(config.swapPath().resolve(group.name()), each));
                    channels.add(new StreamServer.Channel(group.name(), new GroupSource(group.name(), shared, own, log),
                            checkpoint));
                }
                Thread reader = new Thread(shared, "redotap-reader");
                reader.setDaemon(true);
                reader.start();
            }
            try (ServerSocket server = new ServerSocket(config.port())) {
                new StreamServer(channels, err).serve(server);
            }
            return Outcome.EXIT_OK;
        } catch (IOException | SQLException e) {
            err.println("error: " + e);
            return Outcome.EXIT_ERROR;
        }
    }

    /** 로그를 찾고 여는 쪽. 읽는 스레드마다 하나씩 만든다. ASM 접속도 그 수만큼 생긴다. */
    private static DbLogFinder finder(ServeConfig config) {
        AsmAccess asm = config.asmUrl() == null ? null
                : new AsmAccess(config.asmUrl(), config.asmUser(), config.asmPassword());
        return new DbLogFinder(config.dbUrl(), config.dbUser(), config.dbPassword(), asm);
    }

    /** 테이블 묶음 하나를 따로 읽어 보내는 채널. */
    private static StreamServer.Channel channel(ServeConfig config, String name, List<String> tables, Path checkpointFile,
            boolean inTable, ActiveLock lock, TxSwap swap, PrintStream log) throws IOException {
        Checkpoint checkpoint = checkpoint(config, checkpointFile, inTable, lock);
        MessageSource source = new RedoLogSource(
                finder(config),
                new DbDictionarySource(config.dbUrl(), config.dbUser(), config.dbPassword(), config.owners()),
                checkpoint, new TableFilter(config.owners(), tables).without(checkpointTable(config)), log,
                config.pollIntervalMillis(), swap);
        return new StreamServer.Channel(name, source, checkpoint);
    }

    /** 상태를 파일에 두거나, 테이블에 그 파일 이름의 행으로 둔다. */
    /** 받는 쪽에 알릴 이 서버의 주소. 설정에 없으면 이 서버의 호스트 이름을 쓴다. */
    private static String advertised(ServeConfig config) throws IOException {
        String host = config.advertiseHost() != null ? config.advertiseHost()
                : java.net.InetAddress.getLocalHost().getHostName();
        return host + ":" + config.port();
    }

    private static Checkpoint checkpoint(ServeConfig config, Path file, boolean inTable, ActiveLock lock)
            throws IOException {
        return inTable ? new Checkpoint(tableStore(config, file, lock)) : new Checkpoint(file);
    }

    private static TableCheckpointStore tableStore(ServeConfig config, Path file, ActiveLock lock) {
        TableCheckpointStore store = new TableCheckpointStore(config.dbUrl(), config.dbUser(), config.dbPassword(),
                config.checkpointTable(), file.getFileName().toString());
        return lock == null ? store : store.fencedBy(lock.epochRow(), lock.epoch());
    }

    /** 상태를 두는 테이블의 "소유자.테이블". 소유자를 적지 않았으면 접속 계정이다. 이 테이블의 변경은 내보내지 않는다. */
    private static String checkpointTable(ServeConfig config) {
        String table = config.checkpointTable();
        return table.contains(".") ? table : config.dbUser().toUpperCase(java.util.Locale.ROOT) + "." + table;
    }

    private static int runRows(String[] args, PrintStream out, PrintStream err, Function<String, String> env) {
        DbArgs db = dbArgs(args, 2, err, env);
        if (db == null) {
            return Outcome.EXIT_USAGE;
        }
        // 값에 비 ASCII 문자가 있어 실행 환경의 기본 문자셋을 따르지 않는다.
        PrintStream utfOut = new PrintStream(new BufferedOutputStream(out, 1 << 16), false, StandardCharsets.UTF_8);
        PrintStream utfErr = new PrintStream(err, true, StandardCharsets.UTF_8);
        try {
            if (args[0].equals("events")) {
                EventsCommand events = EventsCommand.load(db.url(), db.user(), db.password(), db.filter(), db.scn());
                if (args[1].contains(",")) {
                    return mergedEvents(events, args[1].split(","), utfOut, utfErr);
                }
                return withRedoFile(args[1], utfOut, utfErr, env, file -> events.run(file, args[1], utfOut, utfErr));
            }
            RowsCommand command = RowsCommand.load(db.url(), db.user(), db.password(), db.owners(), db.scn());
            return withRedoFile(args[1], utfOut, utfErr, env, file -> command.run(file, args[1], utfOut, utfErr));
        } catch (SQLException | RedoFormatException e) {
            utfErr.println("error: " + e.getMessage());
            return Outcome.EXIT_ERROR;
        } finally {
            utfOut.flush();
        }
    }

    private static void printHeader(RedoFile file, PrintStream out) {
        RedoFileHeader h = file.header();
        out.println("file            " + file.name());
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
