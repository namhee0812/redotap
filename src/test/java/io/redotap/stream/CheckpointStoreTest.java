package io.redotap.stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.redotap.output.TableFilter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class CheckpointStoreTest {

    /** 적으라고 받은 것을 그대로 들고 있는 저장소. */
    private static final class Memory implements Checkpoint.Store {
        Checkpoint.Saved saved;
        byte[] dictionary;
        final List<Boolean> withDictionary = new ArrayList<>();

        @Override
        public Checkpoint.Saved load() {
            return saved;
        }

        @Override
        public byte[] dictionary(long scn) {
            return dictionary;
        }

        @Override
        public void save(Checkpoint.Saved state, byte[] bytes) {
            saved = state;
            if (bytes != null) {
                dictionary = bytes;
            }
            withDictionary.add(bytes != null);
        }
    }

    @Test
    void theDictionaryIsHandedToTheStoreOnlyWhenTheStartMoves() throws Exception {
        Memory memory = new Memory();
        Checkpoint checkpoint = new Checkpoint(memory);
        assertNull(checkpoint.restart());
        checkpoint.restart(Checkpoint.Restart.ofThreads(Map.of(1, 5L, 2, 7L), 100L, new byte[] {1}));
        checkpoint.confirm(new Resume(120, 3L), null);
        checkpoint.confirm(new Resume(130, 0L), Checkpoint.Restart.ofThreads(Map.of(1, 5L, 2, 7L), 125L, new byte[] {2}));
        checkpoint.confirm(new Resume(140, 0L), Checkpoint.Restart.ofThreads(Map.of(1, 6L, 2, 7L), 135L, new byte[] {3}));
        assertEquals(List.of(true, false, false, true), memory.withDictionary);
        assertEquals(13, memory.saved.sequence());
        assertEquals(135, memory.saved.dictionaryScn());
        assertEquals(new Resume(140, 0L), memory.saved.confirmed());

        Checkpoint again = new Checkpoint(memory);
        assertEquals(Map.of(1, 6L, 2, 7L), again.restart().threads());
        assertArrayEquals(new byte[] {3}, again.restart().dictionary());
        assertEquals(new Resume(140, 0L), again.confirmed());
    }

    @Test
    void startThreadsGoToTextAndBack() throws Exception {
        assertEquals("1=55,2=71", TableCheckpointStore.formatThreads(Map.of(2, 71L, 1, 55L)));
        assertNull(TableCheckpointStore.formatThreads(null));
        assertEquals(Map.of(1, 55L, 2, 71L), TableCheckpointStore.parseThreads("1=55,2=71"));
        assertNull(TableCheckpointStore.parseThreads(null));
    }

    @Test
    void aTableNameWithAnythingElseInItIsRefused() {
        assertTrue(TableCheckpointStore.validTable("REDOTAP_CHECKPOINT"));
        assertTrue(TableCheckpointStore.validTable("CDC.REDOTAP_CHECKPOINT"));
        assertFalse(TableCheckpointStore.validTable("T WHERE 1=1"));
        assertFalse(TableCheckpointStore.validTable("A.B.C"));
    }

    @Test
    void aTableTakenOutOfTheFilterIsNotWanted() {
        TableFilter filter = TableFilter.ofOwners(List.of("CDC")).without("CDC.REDOTAP_CHECKPOINT");
        assertFalse(filter.wants("CDC", "REDOTAP_CHECKPOINT"));
        assertTrue(filter.wants("CDC", "OTHER"));
    }
}
