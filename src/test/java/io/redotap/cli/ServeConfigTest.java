package io.redotap.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ServeConfigTest {

    @TempDir
    Path dir;

    private static final String BASE = "port=50917\ndb.url=jdbc:oracle:thin:@//h:1521/s\ndb.user=cdc\n"
            + "owners=APP\ncheckpoint.file=work/redotap.chk\n";

    private Path write(String text, String permissions) throws IOException {
        Path file = dir.resolve("redotap.conf");
        Files.writeString(file, text);
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString(permissions));
        return file;
    }

    private static ServeConfig load(Path file, Map<String, String> env)
            throws IOException, ServeConfig.InvalidConfigException {
        return ServeConfig.load(file, env::get);
    }

    private String failure(String text, String permissions, Map<String, String> env) throws IOException {
        Path file = write(text, permissions);
        return assertThrows(ServeConfig.InvalidConfigException.class, () -> load(file, env)).getMessage();
    }

    @Test
    void readsEveryKey() throws Exception {
        ServeConfig config = load(write(BASE + "db.password=pw\n", "rw-------"), Map.of());
        assertEquals(50917, config.port());
        assertEquals(ServeConfig.DEFAULT_POLL_INTERVAL_MILLIS, config.pollIntervalMillis());
        assertEquals(ServeConfig.DEFAULT_MEMORY_MAX_MB, config.memoryMaxMb());
        assertEquals("jdbc:oracle:thin:@//h:1521/s", config.dbUrl());
        assertEquals("cdc", config.dbUser());
        assertEquals("pw", config.dbPassword());
        assertEquals(List.of("APP"), config.owners());
    }

    @Test
    void relativePathIsResolvedAgainstTheConfigDirectory() throws Exception {
        ServeConfig config = load(write(BASE, "rw-r--r--"), Map.of(ServeConfig.PASSWORD_ENV, "pw"));
        assertEquals(dir.toAbsolutePath().resolve("work/redotap.chk"), config.checkpointFile());
    }

    @Test
    void absolutePathIsKept() throws Exception {
        String text = BASE.replace("work/redotap.chk", "/var/tmp/x.chk");
        assertEquals(Path.of("/var/tmp/x.chk"),
                load(write(text, "rw-r--r--"), Map.of(ServeConfig.PASSWORD_ENV, "pw")).checkpointFile());
    }

    @Test
    void ownersAreSplitTrimmedAndDeduplicated() throws Exception {
        String text = BASE.replace("owners=APP", "owners= APP , HR,APP,,");
        assertEquals(List.of("APP", "HR"),
                load(write(text, "rw-r--r--"), Map.of(ServeConfig.PASSWORD_ENV, "pw")).owners());
    }

    @Test
    void environmentPasswordWinsOverTheFile() throws Exception {
        ServeConfig config = load(write(BASE + "db.password=file\n", "rw-------"),
                Map.of(ServeConfig.PASSWORD_ENV, "env"));
        assertEquals("env", config.dbPassword());
    }

    @Test
    void environmentPasswordNeedsNoPrivateFile() throws Exception {
        assertEquals("env", load(write(BASE + "db.password=file\n", "rw-r--r--"),
                Map.of(ServeConfig.PASSWORD_ENV, "env")).dbPassword());
    }

    @Test
    void filePasswordNeedsAPrivateFile() throws IOException {
        assertTrue(failure(BASE + "db.password=pw\n", "rw-r-----", Map.of()).contains("chmod 600"));
        assertTrue(failure(BASE + "db.password=pw\n", "rw----r--", Map.of()).contains("chmod 600"));
        assertTrue(failure(BASE + "db.password=pw\n", "rwx------", Map.of()).contains("chmod 600"));
    }

    @Test
    void noPasswordAnywhereFails() throws IOException {
        assertTrue(failure(BASE, "rw-------", Map.of()).contains("no database password"));
        assertTrue(failure(BASE + "db.password=\n", "rw-------", Map.of(ServeConfig.PASSWORD_ENV, ""))
                .contains("no database password"));
    }

    @Test
    void unknownKeyFails() throws IOException {
        assertTrue(failure(BASE + "prot=1\n", "rw-------", Map.of(ServeConfig.PASSWORD_ENV, "pw"))
                .contains("unknown key"));
        assertTrue(failure(BASE + "redo.file=/x\n", "rw-------", Map.of(ServeConfig.PASSWORD_ENV, "pw"))
                .contains("redo.file"));
    }

    @Test
    void missingOrEmptyRequiredKeyFails() throws IOException {
        Map<String, String> env = Map.of(ServeConfig.PASSWORD_ENV, "pw");
        for (String key : List.of("port", "db.url", "db.user", "checkpoint.file")) {
            String without = BASE.lines().filter(l -> !l.startsWith(key + "=")).reduce("", (a, b) -> a + b + "\n");
            assertTrue(failure(without, "rw-------", env).contains("missing " + key), key);
            assertTrue(failure(without + key + "=  \n", "rw-------", env).contains("missing " + key), key);
        }
    }

    @Test
    void tablesNarrowTheOwnersAndMayReplaceThem() throws Exception {
        Map<String, String> env = Map.of(ServeConfig.PASSWORD_ENV, "pw");
        assertEquals(List.of(), load(write(BASE, "rw-------"), env).tables());
        ServeConfig both = load(write(BASE + "tables=APP.A , HR.B,APP.A\n", "rw-------"), env);
        assertEquals(List.of("APP.A", "HR.B"), both.tables());
        assertEquals(List.of("APP", "HR"), both.owners());
        String withoutOwners = BASE.replace("owners=APP\n", "");
        ServeConfig only = load(write(withoutOwners + "tables=HR.B\n", "rw-------"), env);
        assertEquals(List.of("HR"), only.owners());
        assertTrue(failure(withoutOwners, "rw-------", env).contains("no owners and no tables"));
        for (String bad : List.of("A", "APP.", ".A", "APP.A.B")) {
            assertTrue(failure(BASE + "tables=" + bad + "\n", "rw-------", env).contains("not OWNER.TABLE"), bad);
        }
    }

    @Test
    void memoryMaxTakesMegabytesOrGigabytes() throws Exception {
        Map<String, String> env = Map.of(ServeConfig.PASSWORD_ENV, "pw");
        Map<String, Integer> cases = Map.of("128", 128, "128M", 128, "128MB", 128, "128mb", 128, "1G", 1024, "1GB", 1024,
                "2g", 2048, "300 M", 300);
        for (Map.Entry<String, Integer> c : cases.entrySet()) {
            assertEquals(c.getValue(), load(write(BASE + "memory.max=" + c.getKey() + "\n", "rw-------"), env).memoryMaxMb(),
                    c.getKey());
        }
    }

    @Test
    void memoryMaxRejectsOtherShapesAndSizesOutOfRange() throws IOException {
        Map<String, String> env = Map.of(ServeConfig.PASSWORD_ENV, "pw");
        for (String bad : List.of("abc", "128K", "1.5G", "-1G", "128MBB")) {
            assertTrue(failure(BASE + "memory.max=" + bad + "\n", "rw-------", env).contains("not a size"), bad);
        }
        for (String bad : List.of("64M", "0", "2000000M", "99999999999999999999G")) {
            assertTrue(failure(BASE + "memory.max=" + bad + "\n", "rw-------", env).contains("out of range"), bad);
        }
        assertTrue(failure(BASE + "memory.max.mb=512\n", "rw-------", env).contains("unknown key"));
    }

    @Test
    void swapSettingsHaveDefaultsAndLimits() throws Exception {
        Map<String, String> env = Map.of(ServeConfig.PASSWORD_ENV, "pw");
        ServeConfig defaults = load(write(BASE, "rw-------"), env);
        assertEquals(0, defaults.memorySwapMb());
        assertEquals(dir.toAbsolutePath().resolve("work/swap"), defaults.swapPath());
        ServeConfig set = load(write(BASE + "memory.max=1G\nmemory.swap=256M\nswap.path=/var/tmp/rt\n", "rw-------"), env);
        assertEquals(256, set.memorySwapMb());
        assertEquals(Path.of("/var/tmp/rt"), set.swapPath());
        assertTrue(failure(BASE + "memory.max=256M\nmemory.swap=512M\n", "rw-------", env).contains("out of range"));
        assertTrue(failure(BASE + "memory.swap=8M\n", "rw-------", env).contains("out of range"));
    }

    @Test
    void pollIntervalMustBeANumberInRange() throws IOException {
        Map<String, String> env = Map.of(ServeConfig.PASSWORD_ENV, "pw");
        assertTrue(failure(BASE + "poll.interval.ms=abc\n", "rw-------", env).contains("not a number"));
        assertTrue(failure(BASE + "poll.interval.ms=0\n", "rw-------", env).contains("out of range"));
        assertTrue(failure(BASE + "poll.interval.ms=60001\n", "rw-------", env).contains("out of range"));
    }

    @Test
    void portMustBeANumberInRange() throws IOException {
        Map<String, String> env = Map.of(ServeConfig.PASSWORD_ENV, "pw");
        assertTrue(failure(BASE.replace("50917", "abc"), "rw-------", env).contains("not a number"));
        assertTrue(failure(BASE.replace("50917", "0"), "rw-------", env).contains("out of range"));
        assertTrue(failure(BASE.replace("50917", "65536"), "rw-------", env).contains("out of range"));
    }

    @Test
    void ownersOfOnlySeparatorsFails() throws IOException {
        assertTrue(failure(BASE.replace("owners=APP", "owners=,,"), "rw-------",
                Map.of(ServeConfig.PASSWORD_ENV, "pw")).contains("owners"));
    }

    @Test
    void missingFileIsAnIoError() {
        assertThrows(NoSuchFileException.class, () -> load(dir.resolve("none.conf"), Map.of()));
    }
}
