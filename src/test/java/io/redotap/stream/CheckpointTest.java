package io.redotap.stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CheckpointTest {

    @TempDir
    Path dir;

    private static final byte[] DICT_A = {1, 2, 3};
    private static final byte[] DICT_B = {4, 5};

    private Path file() {
        return dir.resolve("sub").resolve("redotap.chk");
    }

    private List<String> names() throws IOException {
        try (Stream<Path> files = Files.list(file().getParent())) {
            return files.map(p -> p.getFileName().toString()).sorted().toList();
        }
    }

    @Test
    void missingFileMeansNothingDecided() throws IOException {
        Checkpoint checkpoint = new Checkpoint(file());
        assertNull(checkpoint.restart());
        assertNull(checkpoint.confirmed());
    }

    @Test
    void restartPointSurvivesReopen() throws IOException {
        new Checkpoint(file()).restart(new Checkpoint.Restart(7, 100, DICT_A));
        Checkpoint.Restart restart = new Checkpoint(file()).restart();
        assertEquals(7, restart.sequence());
        assertEquals(100, restart.scn());
        assertArrayEquals(DICT_A, restart.dictionary());
        assertNull(new Checkpoint(file()).confirmed());
        assertEquals(List.of("redotap.chk", "redotap.chk.dict-100"), names());
    }

    @Test
    void confirmWithoutPointKeepsRestartPoint() throws IOException {
        Checkpoint checkpoint = new Checkpoint(file());
        checkpoint.restart(new Checkpoint.Restart(7, 100, DICT_A));
        checkpoint.confirm(new Resume(150, 3L), null);
        Checkpoint reopened = new Checkpoint(file());
        assertEquals(new Resume(150, 3L), reopened.confirmed());
        assertEquals(7, reopened.restart().sequence());
        assertArrayEquals(DICT_A, reopened.restart().dictionary());
    }

    @Test
    void confirmWithLaterPointMovesRestartPointAndDropsOldDictionary() throws IOException {
        Checkpoint checkpoint = new Checkpoint(file());
        checkpoint.restart(new Checkpoint.Restart(7, 100, DICT_A));
        checkpoint.confirm(new Resume(250, 0L), new Checkpoint.Restart(9, 200, DICT_B));
        Checkpoint.Restart restart = new Checkpoint(file()).restart();
        assertEquals(9, restart.sequence());
        assertEquals(200, restart.scn());
        assertArrayEquals(DICT_B, restart.dictionary());
        assertEquals(List.of("redotap.chk", "redotap.chk.dict-200"), names());
    }

    @Test
    void pointThatIsNotLaterIsIgnored() throws IOException {
        Checkpoint checkpoint = new Checkpoint(file());
        checkpoint.restart(new Checkpoint.Restart(7, 100, DICT_A));
        checkpoint.confirm(new Resume(250, 0L), new Checkpoint.Restart(7, 200, DICT_B));
        checkpoint.restart(new Checkpoint.Restart(6, 300, DICT_B));
        Checkpoint.Restart restart = new Checkpoint(file()).restart();
        assertEquals(7, restart.sequence());
        assertEquals(100, restart.scn());
        assertArrayEquals(DICT_A, restart.dictionary());
        assertEquals(new Resume(250, 0L), new Checkpoint(file()).confirmed());
    }

    @Test
    void confirmBeforeAnyRestartPointStillSaves() throws IOException {
        new Checkpoint(file()).confirm(new Resume(5, 1L), null);
        Checkpoint reopened = new Checkpoint(file());
        assertEquals(new Resume(5, 1L), reopened.confirmed());
        assertNull(reopened.restart());
    }

    @Test
    void noTemporaryFileIsLeft() throws IOException {
        Checkpoint checkpoint = new Checkpoint(file());
        checkpoint.restart(new Checkpoint.Restart(7, 100, DICT_A));
        checkpoint.confirm(new Resume(150, 3L), null);
        assertFalse(names().stream().anyMatch(n -> n.endsWith(".tmp")));
    }

    @Test
    void sequenceWithoutDictionaryIsReadAsNoDictionary() throws IOException {
        Files.createDirectories(file().getParent());
        Files.writeString(file(), "start.sequence=12\n");
        Checkpoint.Restart restart = new Checkpoint(file()).restart();
        assertEquals(12, restart.sequence());
        assertNull(restart.dictionary());
    }

    @Test
    void missingDictionaryFileFailsRestart() throws IOException {
        new Checkpoint(file()).restart(new Checkpoint.Restart(7, 100, DICT_A));
        Files.delete(file().resolveSibling("redotap.chk.dict-100"));
        Checkpoint reopened = new Checkpoint(file());
        assertThrows(IOException.class, reopened::restart);
    }

    @Test
    void valueThatIsNotANumberFailsOpen() throws IOException {
        Files.createDirectories(file().getParent());
        Files.writeString(file(), "start.sequence=abc\n");
        IOException e = assertThrows(IOException.class, () -> new Checkpoint(file()));
        assertTrue(e.getMessage().contains("not a number"));
    }
}
