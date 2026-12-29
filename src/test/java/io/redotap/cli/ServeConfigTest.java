package io.redotap.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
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
    void asmIsOffWhenItsKeysAreAbsent() throws Exception {
        ServeConfig config = load(write(BASE + "db.password=pw\n", "rw-------"), Map.of(ServeConfig.ASM_PASSWORD_ENV, "x"));
        assertNull(config.asmUrl());
        assertNull(config.asmUser());
        assertNull(config.asmPassword());
    }

    @Test
    void asmKeysAreReadAndTheEnvironmentPasswordWins() throws Exception {
        String asm = "asm.url=jdbc:oracle:thin:@//h:1521/+ASM\nasm.user=tap\n";
        ServeConfig file = load(write(BASE + "db.password=pw\n" + asm + "asm.password=ap\n", "rw-------"), Map.of());
        assertEquals("jdbc:oracle:thin:@//h:1521/+ASM", file.asmUrl());
        assertEquals("tap", file.asmUser());
        assertEquals("ap", file.asmPassword());
        ServeConfig env = load(write(BASE + asm + "asm.password=ap\n", "rw-------"),
                Map.of(ServeConfig.PASSWORD_ENV, "pw", ServeConfig.ASM_PASSWORD_ENV, "ep"));
        assertEquals("ep", env.asmPassword());
    }

    @Test
    void incompleteAsmKeysFail() throws IOException {
        Map<String, String> db = Map.of(ServeConfig.PASSWORD_ENV, "pw");
        assertTrue(failure(BASE + "asm.url=u\n", "rw-r--r--", db).contains("missing asm.user"));
        assertTrue(failure(BASE + "asm.user=tap\n", "rw-r--r--", db).contains("missing asm.url"));
        assertTrue(failure(BASE + "asm.password=ap\n", "rw-------", db).contains("asm.password without asm.url"));
        assertTrue(failure(BASE + "asm.url=u\nasm.user=tap\n", "rw-r--r--", db).contains("no ASM password"));
        assertTrue(failure(BASE + "asm.url=u\nasm.user=tap\nasm.password=ap\n", "rw-r--r--", db).contains("chmod 600"));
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

    private static final Map<String, String> ENV = Map.of(ServeConfig.PASSWORD_ENV, "pw");
    private static final String NO_OWNERS = BASE.replace("owners=APP\n", "");

    @Test
    void withoutGroupLinesThereAreNoGroups() throws Exception {
        ServeConfig config = load(write(BASE + "groups.max=3\n", "rw-------"), ENV);
        assertEquals(List.of(), config.groups());
        assertEquals(3, config.groupsMax());
        assertEquals(null, config.heartbeatTable());
        assertEquals(ServeConfig.DEFAULT_QUEUE_MAX_MB, config.queueMaxMb());
    }

    @Test
    void groupsAreReadInNameOrderAndTheirOwnersAreAdded() throws Exception {
        ServeConfig config = load(write(NO_OWNERS + "groups.max=2\ngroup.pay=HR.P , APP.Q,HR.P\n"
                + "group.orders=APP.A\nheartbeat.table=CDC.HB\nqueue.max=2G\n", "rw-------"), ENV);
        assertEquals(List.of(new ServeConfig.Group("orders", List.of("APP.A")),
                new ServeConfig.Group("pay", List.of("HR.P", "APP.Q"))), config.groups());
        assertEquals(List.of("APP", "HR", "CDC"), config.owners());
        assertEquals(List.of(), config.tables());
        assertEquals("CDC.HB", config.heartbeatTable());
        assertEquals(2048, config.queueMaxMb());
    }

    @Test
    void aTableInTwoGroupsIsRefusedWithBothNames() throws Exception {
        assertEquals("table APP.B is in both group orders and group pay",
                failure(BASE + "groups.max=2\ngroup.pay=APP.C,APP.B\ngroup.orders=APP.A,APP.B\n", "rw-------", ENV));
    }

    @Test
    void tablesAndGroupsTogetherAreRefused() throws Exception {
        assertTrue(failure(BASE + "groups.max=1\ntables=APP.A\ngroup.g=APP.B\n", "rw-------", ENV)
                .contains("both tables and group.g"));
    }

    @Test
    void moreGroupsThanTheLimitAreRefused() throws Exception {
        assertTrue(failure(BASE + "groups.max=1\ngroup.a=APP.A\ngroup.b=APP.B\n", "rw-------", ENV)
                .contains("2 groups in"));
        assertTrue(failure(BASE + "group.a=APP.A\n", "rw-------", ENV).contains("missing groups.max"));
        for (String bad : List.of("0", "-1", "x", "61")) {
            assertTrue(failure(BASE + "groups.max=" + bad + "\n", "rw-------", ENV).contains("groups.max"), bad);
        }
        assertEquals(1, load(write(BASE + "groups.max=1\ngroup.a=APP.A\n", "rw-------"), ENV).groups().size());
    }

    @Test
    void groupLinesAreChecked() throws Exception {
        assertTrue(failure(BASE + "groups.max=1\ngroup.a=\n", "rw-------", ENV).contains("group a in"));
        assertTrue(failure(BASE + "groups.max=1\ngroup.a=APP\n", "rw-------", ENV).contains("not OWNER.TABLE"));
        for (String bad : List.of("group.=APP.A", "group.a.b=APP.A", "group.a\\ b=APP.A")) {
            assertTrue(failure(BASE + "groups.max=1\n" + bad + "\n", "rw-------", ENV).contains("group name"), bad);
        }
    }

    @Test
    void heartbeatTableBelongsToNoGroupAndNeedsGroups() throws Exception {
        assertTrue(failure(BASE + "heartbeat.table=CDC.HB\n", "rw-------", ENV).contains("only with group."));
        assertEquals("table CDC.HB is heartbeat.table and is also in group a",
                failure(BASE + "groups.max=1\ngroup.a=APP.A,CDC.HB\nheartbeat.table=CDC.HB\n", "rw-------", ENV));
        assertTrue(failure(BASE + "groups.max=1\ngroup.a=APP.A\nheartbeat.table=HB\n", "rw-------", ENV)
                .contains("not OWNER.TABLE"));
    }

    @Test
    void queueMaxIsASize() throws Exception {
        assertEquals(64, load(write(BASE + "queue.max=64\n", "rw-------"), ENV).queueMaxMb());
        for (String bad : List.of("8M", "x", "-1")) {
            assertTrue(failure(BASE + "queue.max=" + bad + "\n", "rw-------", ENV).contains("queue.max"), bad);
        }
    }
}
