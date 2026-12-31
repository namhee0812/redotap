package io.redotap.cli;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.regex.Pattern;
import java.util.regex.Matcher;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;

/**
 * 서버 설정. "키=값" 줄로 된 파일에서 읽는다. 파일 경로 값이 상대 경로면 설정 파일이 있는 디렉토리 기준이다.
 *
 * @param port 받는 쪽이 접속하는 포트
 * @param checkpointFile 확인받은 위치를 적는 파일
 * @param owners 내보낼 테이블의 소유자. tables 에 나온 소유자도 들어 있다
 * @param tables 내보낼 테이블("소유자.테이블"). 비어 있으면 소유자의 테이블 전부
 * @param pollIntervalMillis 로그 끝에서 새 redo 를 다시 확인하기까지 쉬는 시간
 * @param memoryMaxMb 힙의 상한(MB). 실행 스크립트가 이 값으로 JVM 을 띄운다
 * @param memorySwapMb 열린 트랜잭션이 메모리에서 이만큼(MB)을 넘으면 디스크로 내린다. 0 이면 힙 상한에서 정한다
 * @param swapPath 내린 연산을 두는 디렉토리
 * @param groups 커넥터마다 따로 보낼 테이블 묶음. 이름 순이다. 비어 있으면 커넥터 하나에 전부 보낸다
 * @param groupsMax 둘 수 있는 그룹 수. 그룹이 없으면 0 일 수 있다
 * @param heartbeatTable 모든 그룹에 보내는 테이블("소유자.테이블"). 없으면 null
 * @param queueMaxMb 그룹 하나가 아직 보내지 못한 것을 이만큼(MB)까지 들고 있는다
 * @param checkpointStore 다시 시작할 상태를 두는 곳. "file", "table", 또는 DB 를 보고 고르는 "auto"
 * @param checkpointTable 상태를 테이블에 둘 때의 테이블 이름. 소유자를 붙여도 된다
 * @param advertiseHost 받는 쪽이 이 서버에 붙을 때 쓸 호스트. 안 적었으면 NULL
 */
public record ServeConfig(int port, Path checkpointFile, String dbUrl, String dbUser, String dbPassword,
        List<String> owners, List<String> tables, long pollIntervalMillis, int memoryMaxMb, int memorySwapMb,
        Path swapPath, List<Group> groups, int groupsMax, String heartbeatTable, int queueMaxMb,
        String asmUrl, String asmUser, String asmPassword, String checkpointStore, String checkpointTable,
        String advertiseHost) {

    /**
     * 커넥터 하나가 받는 테이블 묶음.
     *
     * @param name 커넥터가 접속할 때 대는 이름
     * @param tables "소유자.테이블" 들
     */
    public record Group(String name, List<String> tables) {
    }

    private static final String GROUP_PREFIX = "group.";
    private static final Pattern GROUP_NAME = Pattern.compile("[A-Za-z0-9_-]+");
    /** 읽는 쪽이 그룹을 비트 하나씩으로 표시해서 이보다 많이 둘 수 없다. */
    private static final int MAX_GROUPS = 60;
    public static final int DEFAULT_QUEUE_MAX_MB = 4096;
    private static final int MIN_QUEUE_MB = 16;

    public static final long DEFAULT_POLL_INTERVAL_MILLIS = 50;
    public static final int DEFAULT_MEMORY_MAX_MB = 512;
    public static final String DEFAULT_SWAP_PATH = "work/swap";
    private static final int MIN_MEMORY_MB = 128;
    private static final int MIN_SWAP_MB = 16;
    private static final int MAX_MEMORY_MB = 1_048_576;
    private static final Pattern MEMORY = Pattern.compile("(\\d+)\\s*(|M|MB|G|GB)", Pattern.CASE_INSENSITIVE);

    public static final String DEFAULT_CHECKPOINT_TABLE = "REDOTAP_CHECKPOINT";
    private static final java.util.regex.Pattern ADVERTISE_HOST = java.util.regex.Pattern.compile("[A-Za-z0-9._:\\-]{1,255}");
    private static final Set<String> CHECKPOINT_STORES = Set.of("auto", "file", "table");
    private static final Pattern TABLE_NAME = Pattern.compile("[A-Za-z][A-Za-z0-9_$#]*(\\.[A-Za-z][A-Za-z0-9_$#]*)?");

    public static final String PASSWORD_ENV = "REDOTAP_DB_PASSWORD";
    public static final String ASM_PASSWORD_ENV = "REDOTAP_ASM_PASSWORD";

    private static final Set<String> KEYS = Set.of("port", "checkpoint.file", "db.url", "db.user",
            "db.password", "owners", "tables", "poll.interval.ms", "memory.max", "memory.swap", "swap.path", "groups.max",
            "heartbeat.table", "queue.max", "asm.url", "asm.user", "asm.password", "checkpoint.store", "checkpoint.table",
            "advertise.host");

    /** 설정이 잘못됐을 때. 메시지는 그대로 사용자에게 보여 준다. */
    public static final class InvalidConfigException extends Exception {
        private static final long serialVersionUID = 1L;

        InvalidConfigException(String message) {
            super(message);
        }
    }

    /**
     * 비밀번호는 환경 변수에 있으면 그것을, 없으면 파일의 db.password, asm.password 를 쓴다.
     * 파일에 비밀번호가 있으면 소유자만 읽을 수 있는 파일이어야 한다.
     */
    public static ServeConfig load(Path file, Function<String, String> env) throws IOException, InvalidConfigException {
        Properties p = new Properties();
        try (Reader in = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            p.load(in);
        }
        for (String key : p.stringPropertyNames()) {
            if (!KEYS.contains(key) && !key.startsWith(GROUP_PREFIX)) {
                throw new InvalidConfigException("unknown key in " + file + ": " + key);
            }
        }
        Path base = file.toAbsolutePath().getParent();
        int port;
        try {
            port = Integer.parseInt(required(p, file, "port"));
        } catch (NumberFormatException e) {
            throw new InvalidConfigException("port in " + file + " is not a number");
        }
        if (port < 1 || port > 65535) {
            throw new InvalidConfigException("port in " + file + " is out of range: " + port);
        }
        List<String> tables = list(p, "tables");
        List<String> owners = list(p, "owners");
        for (String table : tables) {
            addOwner(owners, "tables", table, file);
        }
        List<Group> groups = groups(p, file, owners);
        if (!groups.isEmpty() && !tables.isEmpty()) {
            throw new InvalidConfigException("both tables and " + GROUP_PREFIX + groups.get(0).name() + " in " + file
                    + ": use one of them");
        }
        int groupsMax = 0;
        String groupsMaxText = p.getProperty("groups.max", "").trim();
        if (!groupsMaxText.isEmpty()) {
            try {
                groupsMax = Integer.parseInt(groupsMaxText);
            } catch (NumberFormatException e) {
                throw new InvalidConfigException("groups.max in " + file + " is not a number");
            }
            if (groupsMax < 1 || groupsMax > MAX_GROUPS) {
                throw new InvalidConfigException("groups.max in " + file + " is out of range: " + groupsMax);
            }
        } else if (!groups.isEmpty()) {
            throw new InvalidConfigException("missing groups.max in " + file);
        }
        if (groups.size() > groupsMax) {
            throw new InvalidConfigException(groups.size() + " groups in " + file + " but groups.max is " + groupsMax);
        }
        String heartbeat = p.getProperty("heartbeat.table", "").trim();
        if (heartbeat.isEmpty()) {
            heartbeat = null;
        } else {
            if (groups.isEmpty()) {
                throw new InvalidConfigException("heartbeat.table in " + file + " is used only with " + GROUP_PREFIX
                        + "NAME: without groups add the table to tables");
            }
            addOwner(owners, "heartbeat.table", heartbeat, file);
            for (Group group : groups) {
                if (group.tables().contains(heartbeat)) {
                    throw new InvalidConfigException("table " + heartbeat + " is heartbeat.table and is also in group "
                            + group.name());
                }
            }
        }
        int queueMb = DEFAULT_QUEUE_MAX_MB;
        String queueText = p.getProperty("queue.max", "").trim();
        if (!queueText.isEmpty()) {
            queueMb = megabytes("queue.max", queueText, file, MIN_QUEUE_MB, MAX_MEMORY_MB);
        }
        if (owners.isEmpty()) {
            throw new InvalidConfigException("no owners and no tables in " + file);
        }
        long poll = DEFAULT_POLL_INTERVAL_MILLIS;
        String pollText = p.getProperty("poll.interval.ms", "").trim();
        if (!pollText.isEmpty()) {
            try {
                poll = Long.parseLong(pollText);
            } catch (NumberFormatException e) {
                throw new InvalidConfigException("poll.interval.ms in " + file + " is not a number");
            }
            if (poll < 1 || poll > 60_000) {
                throw new InvalidConfigException("poll.interval.ms in " + file + " is out of range: " + poll);
            }
        }
        int memory = DEFAULT_MEMORY_MAX_MB;
        String memoryText = p.getProperty("memory.max", "").trim();
        if (!memoryText.isEmpty()) {
            memory = megabytes("memory.max", memoryText, file, MIN_MEMORY_MB, MAX_MEMORY_MB);
        }
        int swapMb = 0;
        String swapText = p.getProperty("memory.swap", "").trim();
        if (!swapText.isEmpty()) {
            swapMb = megabytes("memory.swap", swapText, file, MIN_SWAP_MB, memory);
        }
        Path swapPath = base.resolve(p.getProperty("swap.path", DEFAULT_SWAP_PATH).trim());
        String password = env.apply(PASSWORD_ENV);
        if (password == null || password.isEmpty()) {
            password = p.getProperty("db.password", "").trim();
            if (password.isEmpty()) {
                throw new InvalidConfigException("no database password: set db.password in " + file + " or " + PASSWORD_ENV);
            }
            checkPrivate(file);
        }
        // ASM 접속은 redo 가 ASM 에 있을 때만 적는다. 적으려면 셋 다 있어야 한다.
        String asmUrl = p.getProperty("asm.url", "").trim();
        String asmUser = p.getProperty("asm.user", "").trim();
        String asmPassword = null;
        if (asmUrl.isEmpty() && asmUser.isEmpty()) {
            if (!p.getProperty("asm.password", "").trim().isEmpty()) {
                throw new InvalidConfigException("asm.password without asm.url in " + file);
            }
            asmUrl = null;
            asmUser = null;
        } else {
            asmUrl = required(p, file, "asm.url");
            asmUser = required(p, file, "asm.user");
            asmPassword = env.apply(ASM_PASSWORD_ENV);
            if (asmPassword == null || asmPassword.isEmpty()) {
                asmPassword = p.getProperty("asm.password", "").trim();
                if (asmPassword.isEmpty()) {
                    throw new InvalidConfigException("no ASM password: set asm.password in " + file + " or " + ASM_PASSWORD_ENV);
                }
                checkPrivate(file);
            }
        }
        String store = p.getProperty("checkpoint.store", "auto").trim().toLowerCase(Locale.ROOT);
        if (!CHECKPOINT_STORES.contains(store)) {
            throw new InvalidConfigException("checkpoint.store in " + file + " must be auto, file or table: " + store);
        }
        String table = p.getProperty("checkpoint.table", DEFAULT_CHECKPOINT_TABLE).trim().toUpperCase(Locale.ROOT);
        if (!TABLE_NAME.matcher(table).matches()) {
            throw new InvalidConfigException("checkpoint.table in " + file + " is not a table name: " + table);
        }
        String advertise = p.getProperty("advertise.host", "").trim();
        if (!advertise.isEmpty() && !ADVERTISE_HOST.matcher(advertise).matches()) {
            throw new InvalidConfigException("advertise.host in " + file + " is not a host name or address: " + advertise);
        }
        return new ServeConfig(port, base.resolve(required(p, file, "checkpoint.file")), required(p, file, "db.url"),
                required(p, file, "db.user"), password, owners, tables, poll, memory, swapMb, swapPath,
                groups, groupsMax, heartbeat, queueMb, asmUrl, asmUser, asmPassword, store, table,
                advertise.isEmpty() ? null : advertise);
    }

    /** "group.이름" 줄들을 이름 순으로 읽는다. 한 테이블은 한 그룹에만 들 수 있다. 테이블의 소유자를 owners 에 더한다. */
    private static List<Group> groups(Properties p, Path file, List<String> owners) throws InvalidConfigException {
        Map<String, List<String>> byName = new TreeMap<>();
        for (String key : p.stringPropertyNames()) {
            if (key.startsWith(GROUP_PREFIX)) {
                String name = key.substring(GROUP_PREFIX.length());
                if (!GROUP_NAME.matcher(name).matches()) {
                    throw new InvalidConfigException("group name in " + file
                            + " must be letters, digits, _ or -: " + key);
                }
                byName.put(name, list(p, key));
            }
        }
        List<Group> groups = new ArrayList<>();
        Map<String, String> groupOf = new TreeMap<>();
        for (Map.Entry<String, List<String>> entry : byName.entrySet()) {
            String name = entry.getKey();
            if (entry.getValue().isEmpty()) {
                throw new InvalidConfigException("group " + name + " in " + file + " has no tables");
            }
            for (String table : entry.getValue()) {
                addOwner(owners, GROUP_PREFIX + name, table, file);
                String other = groupOf.put(table, name);
                if (other != null) {
                    throw new InvalidConfigException("table " + table + " is in both group " + other + " and group "
                            + name);
                }
            }
            groups.add(new Group(name, List.copyOf(entry.getValue())));
        }
        return groups;
    }

    /** "소유자.테이블" 꼴인지 보고 그 소유자가 owners 에 없으면 더한다. */
    private static void addOwner(List<String> owners, String key, String table, Path file)
            throws InvalidConfigException {
        int dot = table.indexOf('.');
        if (dot <= 0 || dot == table.length() - 1 || table.indexOf('.', dot + 1) >= 0) {
            throw new InvalidConfigException(key + " in " + file + " has an entry that is not OWNER.TABLE: " + table);
        }
        if (!owners.contains(table.substring(0, dot))) {
            owners.add(table.substring(0, dot));
        }
    }

    /** "512", "512M", "512MB", "2G", "2GB" 를 MB 로 바꾼다. 단위가 없으면 MB 다. 대소문자는 가리지 않는다. */
    private static int megabytes(String key, String text, Path file, int min, int max) throws InvalidConfigException {
        Matcher m = MEMORY.matcher(text);
        if (!m.matches()) {
            throw new InvalidConfigException(key + " in " + file + " is not a size like 512M or 2G: " + text);
        }
        long value;
        try {
            value = Long.parseLong(m.group(1));
        } catch (NumberFormatException e) {
            value = Long.MAX_VALUE;
        }
        boolean gigabytes = m.group(2).toUpperCase(Locale.ROOT).startsWith("G");
        if (value > MAX_MEMORY_MB) {
            value = MAX_MEMORY_MB + 1;
        }
        long mb = gigabytes ? value * 1024 : value;
        if (mb < min || mb > max) {
            throw new InvalidConfigException(key + " in " + file + " is out of range (" + min + "M to " + max + "M): " + text);
        }
        return (int) mb;
    }

    /** 쉼표로 나눈 값들. 키가 없으면 빈 목록이다. 겹친 값은 한 번만 둔다. */
    private static List<String> list(Properties p, String key) {
        List<String> values = new ArrayList<>(new LinkedHashSet<>(List.of(p.getProperty(key, "").trim().split("\\s*,\\s*"))));
        values.removeIf(String::isEmpty);
        return values;
    }

    private static String required(Properties p, Path file, String key) throws InvalidConfigException {
        String value = p.getProperty(key, "").trim();
        if (value.isEmpty()) {
            throw new InvalidConfigException("missing " + key + " in " + file);
        }
        return value;
    }

    /** POSIX 권한이 없는 파일 시스템에서는 검사하지 않는다. */
    private static void checkPrivate(Path file) throws IOException, InvalidConfigException {
        Set<PosixFilePermission> permissions;
        try {
            permissions = Files.getPosixFilePermissions(file);
        } catch (UnsupportedOperationException e) {
            return;
        }
        for (PosixFilePermission permission : permissions) {
            if (permission != PosixFilePermission.OWNER_READ && permission != PosixFilePermission.OWNER_WRITE) {
                throw new InvalidConfigException(file + " holds a password and must be readable by its owner only (chmod 600)");
            }
        }
    }
}
