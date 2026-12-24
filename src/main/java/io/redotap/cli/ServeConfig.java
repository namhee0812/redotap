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
import java.util.Properties;
import java.util.Set;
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
 */
public record ServeConfig(int port, Path checkpointFile, String dbUrl, String dbUser, String dbPassword,
        List<String> owners, List<String> tables, long pollIntervalMillis, int memoryMaxMb, int memorySwapMb,
        Path swapPath) {

    public static final long DEFAULT_POLL_INTERVAL_MILLIS = 50;
    public static final int DEFAULT_MEMORY_MAX_MB = 512;
    public static final String DEFAULT_SWAP_PATH = "work/swap";
    private static final int MIN_MEMORY_MB = 128;
    private static final int MIN_SWAP_MB = 16;
    private static final int MAX_MEMORY_MB = 1_048_576;
    private static final Pattern MEMORY = Pattern.compile("(\\d+)\\s*(|M|MB|G|GB)", Pattern.CASE_INSENSITIVE);

    public static final String PASSWORD_ENV = "REDOTAP_DB_PASSWORD";

    private static final Set<String> KEYS = Set.of("port", "checkpoint.file", "db.url", "db.user",
            "db.password", "owners", "tables", "poll.interval.ms", "memory.max", "memory.swap", "swap.path");

    /** 설정이 잘못됐을 때. 메시지는 그대로 사용자에게 보여 준다. */
    public static final class InvalidConfigException extends Exception {
        private static final long serialVersionUID = 1L;

        InvalidConfigException(String message) {
            super(message);
        }
    }

    /**
     * 비밀번호는 환경 변수에 있으면 그것을, 없으면 파일의 db.password 를 쓴다.
     * 파일에 비밀번호가 있으면 소유자만 읽을 수 있는 파일이어야 한다.
     */
    public static ServeConfig load(Path file, Function<String, String> env) throws IOException, InvalidConfigException {
        Properties p = new Properties();
        try (Reader in = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            p.load(in);
        }
        for (String key : p.stringPropertyNames()) {
            if (!KEYS.contains(key)) {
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
            int dot = table.indexOf('.');
            if (dot <= 0 || dot == table.length() - 1 || table.indexOf('.', dot + 1) >= 0) {
                throw new InvalidConfigException("tables in " + file + " has an entry that is not OWNER.TABLE: " + table);
            }
            if (!owners.contains(table.substring(0, dot))) {
                owners.add(table.substring(0, dot));
            }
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
        return new ServeConfig(port, base.resolve(required(p, file, "checkpoint.file")), required(p, file, "db.url"),
                required(p, file, "db.user"), password, owners, tables, poll, memory, swapMb, swapPath);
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
                throw new InvalidConfigException(file + " holds db.password and must be readable by its owner only (chmod 600)");
            }
        }
    }
}
