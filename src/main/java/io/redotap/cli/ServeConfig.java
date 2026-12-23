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
import java.util.Properties;
import java.util.Set;
import java.util.function.Function;

/**
 * 서버 설정. "키=값" 줄로 된 파일에서 읽는다. 파일 경로 값이 상대 경로면 설정 파일이 있는 디렉토리 기준이다.
 *
 * @param port 받는 쪽이 접속하는 포트
 * @param checkpointFile 확인받은 위치를 적는 파일
 * @param redoFile 읽을 온라인 로그 파일
 * @param owners 내보낼 테이블의 소유자
 */
public record ServeConfig(int port, Path checkpointFile, Path redoFile, String dbUrl, String dbUser, String dbPassword,
        List<String> owners) {

    public static final String PASSWORD_ENV = "REDOTAP_DB_PASSWORD";

    private static final Set<String> KEYS = Set.of("port", "checkpoint.file", "redo.file", "db.url", "db.user",
            "db.password", "owners");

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
        List<String> owners = new ArrayList<>(new LinkedHashSet<>(List.of(required(p, file, "owners").split("\\s*,\\s*"))));
        owners.removeIf(String::isEmpty);
        if (owners.isEmpty()) {
            throw new InvalidConfigException("owners in " + file + " is empty");
        }
        String password = env.apply(PASSWORD_ENV);
        if (password == null || password.isEmpty()) {
            password = p.getProperty("db.password", "").trim();
            if (password.isEmpty()) {
                throw new InvalidConfigException("no database password: set db.password in " + file + " or " + PASSWORD_ENV);
            }
            checkPrivate(file);
        }
        return new ServeConfig(port, base.resolve(required(p, file, "checkpoint.file")),
                base.resolve(required(p, file, "redo.file")), required(p, file, "db.url"), required(p, file, "db.user"),
                password, owners);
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
