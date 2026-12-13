package io.mrarm.irc.storage;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.database.Cursor;
import android.database.DatabaseUtils;
import android.database.sqlite.SQLiteDatabase;

import org.junit.Ignore;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.SQLiteMode;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;

import io.mrarm.irc.storage.db.ChatLogDatabase;
import io.mrarm.irc.storage.db.ConversationStateEntity;
import io.mrarm.irc.storage.db.MessageEntity;

/**
 * Secure wipe, backup snapshot and restore of {@link MessageStorageRepository}, checked on the
 * database files themselves (see {@link StorageTestBase}).
 * <p>
 * A wipe test stores rows whose text holds a unique marker, deletes them, then scans the raw
 * bytes of chatlogs.db and chatlogs.db-wal for the marker. A row that is kept gets a second
 * marker, which must be found: it shows that the scan sees committed text at all.
 * <p>
 * The restore tests replay step 9 of {@code BackupManager.restoreBackup()} (close Room and
 * block it, delete chatlogs.db with its -wal and -shm, copy the backup copy in, unblock),
 * because the full restore needs a complete ZIP backup.
 * <p>
 * Tests marked {@code @Ignore} describe the intended behaviour of known defects. They are
 * enabled when the defect is fixed.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, application = Application.class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
public class MessageStorageSecureDeleteTest extends StorageTestBase {

    private static final String WIPED = "#wipe";
    private static final String KEPT = "#keep";
    // Bounds the delete loop if the writer stalls; await() then reports the stall as a timeout
    private static final int MAX_DELETE_ROUNDS = 10_000;

    /* ---------- Secure wipe ---------- */

    @Test
    public void deleteLogsForChannel_leavesNoTextOfTheDeletedRowsOnDisk() throws Exception {
        String wiped = marker("wiped");
        String kept = marker("kept");
        insertRows(SERVER_A, WIPED, 20, wiped);
        insertRows(SERVER_A, KEPT, 20, kept);

        runOnDb(() -> mRepo.deleteLogsForChannel(SERVER_A, WIPED));

        assertNoTextOnDisk(wiped);
        assertTrue("kept rows must be readable in chatlogs.db", fileContains(dbFile(), kept));
    }

    @Test
    public void deleteMessages_leavesNoTextOfTheDeletedRowsOnDisk() throws Exception {
        String wiped = marker("wiped");
        String kept = marker("kept");
        List<Long> doomed = insertRows(SERVER_A, WIPED, 20, wiped);
        insertRows(SERVER_A, KEPT, 20, kept);

        runOnDb(() -> mRepo.deleteMessages(doomed));

        assertNoTextOnDisk(wiped);
        assertTrue("kept rows must be readable in chatlogs.db", fileContains(dbFile(), kept));
    }

    @Test
    public void deleteLogsForServer_leavesNoTextOfTheDeletedRowsOnDisk() throws Exception {
        String wiped = marker("wiped");
        String kept = marker("kept");
        insertRows(SERVER_A, WIPED, 20, wiped);
        insertRows(SERVER_B, KEPT, 20, kept);

        runOnDb(() -> mRepo.deleteLogsForServer(SERVER_A));

        assertNoTextOnDisk(wiped);
        assertTrue("kept rows must be readable in chatlogs.db", fileContains(dbFile(), kept));
    }

    @Test
    public void deleteAllLogs_wipesAndShrinksTheFile() throws Exception {
        String wiped = marker("wiped");
        // About 1 KB per row, so the rows fill many pages
        List<Long> rows = insertRows(SERVER_A, WIPED, 200, wiped + "x".repeat(1000));
        // A delete ends with a TRUNCATE checkpoint: every row is now in chatlogs.db itself
        runOnDb(() -> mRepo.deleteMessages(Collections.singletonList(rows.get(0))));
        long sizeBefore = dbFile().length();

        runOnDb(() -> mRepo.deleteAllLogs());

        assertNoTextOnDisk(wiped);
        assertTrue("VACUUM must shrink chatlogs.db: before " + sizeBefore + ", after "
                + dbFile().length(), dbFile().length() < sizeBefore);
        assertEquals("ok", integrityCheck());
    }

    @Test
    public void deleteWhileAnotherServerWrites_losesNoRowAndKeepsTheFileValid() throws Exception {
        insertRows(SERVER_A, WIPED, 50);
        List<MessageEntity> live = new ArrayList<>();
        for (int i = 0; i < 300; i++)
            live.add(MessageEntity.from(SERVER_B, KEPT, message("bob", "live-" + i, T0 + i, false)));

        ExecutorService writer = mSchedulers.newSerialExecutor("StorageTest-writer");
        try {
            // Server B keeps inserting from its own thread, as its pipeline thread would
            Future<Object> writes = writer.submit(() -> {
                for (MessageEntity e : live)
                    mRepo.insertMessage(e);
                return null;
            });
            runOnDb(() -> {
                int deletes = 0;
                do {
                    mRepo.deleteLogsForChannel(SERVER_A, WIPED);
                    mRepo.insertMessage(MessageEntity.from(SERVER_A, WIPED,
                            message("bob", "again-" + deletes, T0 + deletes, false)));
                    deletes++;
                } while ((!writes.isDone() || deletes < 3) && deletes < MAX_DELETE_ROUNDS);
                mRepo.deleteLogsForChannel(SERVER_A, WIPED);
            });
            await(writes);
        } finally {
            writer.shutdownNow();
        }

        assertEquals(300L, count(SERVER_B));
        assertEquals(0L, count(SERVER_A));
        assertEquals("ok", integrityCheck());
    }

    // The quota cleanup deletes with secure_delete on, but never checkpoints: the frames that
    // hold the original rows stay in chatlogs.db-wal until a later checkpoint rewrites them.
    @Ignore("S35: quota cleanup does not run a TRUNCATE checkpoint after its delete")
    @Test
    public void quotaCleanup_leavesNoTextOfTheDeletedRowsOnDisk() throws Exception {
        String wiped = marker("wiped");
        insertRows(SERVER_A, WIPED, 20, wiped);

        MessageStorageRepository.CleanupResult r = onDb(() -> mRepo.enforceServerLimit(SERVER_A, 0));

        assertEquals(20, r.rowsDeleted);
        assertNoTextOnDisk(wiped);
    }

    /* ---------- Snapshot and restore ---------- */

    @Test
    public void snapshotTo_writesAValidCopyOfEveryCommittedRow() throws Exception {
        insertRows(SERVER_A, KEPT, 30);
        File snapshot = new File(mContext.getCacheDir(), "snapshot.db");

        runOnDb(() -> mRepo.snapshotTo(snapshot));
        // Room stays open: later writes go on, and are not part of the snapshot
        insertRows(SERVER_A, KEPT, 1);

        assertEquals(31L, count(SERVER_A));
        SQLiteDatabase copy = SQLiteDatabase.openDatabase(snapshot.getPath(), null,
                SQLiteDatabase.OPEN_READWRITE);
        try {
            assertEquals(30L, DatabaseUtils.queryNumEntries(copy, "messages_logs"));
            try (Cursor c = copy.rawQuery("PRAGMA integrity_check", null)) {
                assertTrue(c.moveToFirst());
                assertEquals("ok", c.getString(0));
            }
        } finally {
            copy.close();
        }
    }

    @Test
    public void snapshotThenRestore_bringsBackTheSnapshotState() throws Exception {
        List<Long> saved = new ArrayList<>();
        for (int i = 0; i < 5; i++)
            saved.add(insert(SERVER_A, KEPT, "alice", "p" + i, T0 + i * 1000L, true));
        ensureState(SERVER_A, KEPT);
        runOnDb(() -> db().conversationStateDao().markRead(SERVER_A, KEPT, saved.get(4)));
        File snapshot = new File(mContext.getCacheDir(), "snapshot.db");
        runOnDb(() -> mRepo.snapshotTo(snapshot));

        // Changes after the backup: all of them must be gone after the restore
        insertRows(SERVER_A, "#after", 3);
        runOnDb(() -> mRepo.deleteLogsForChannel(SERVER_A, KEPT));

        restoreFrom(snapshot);

        assertEquals(saved, ids(SERVER_A, KEPT));
        assertEquals(Collections.emptyList(), ids(SERVER_A, "#after"));
        ConversationStateEntity state = onDb(() -> db().conversationStateDao().get(SERVER_A, KEPT));
        assertEquals((long) saved.get(4), state.lastReadId);
        // The reopened database still has the playback dedupe index
        assertEquals((long) saved.get(2), insert(SERVER_A, KEPT, "alice", "p2", T0 + 2000L, true));
        assertEquals("ok", integrityCheck());
    }

    @Test
    public void databaseCannotBeOpenedWhileARestoreIsInProgress() throws Exception {
        insertRows(SERVER_A, KEPT, 1);
        MessageEntity e = MessageEntity.from(SERVER_A, KEPT, message("bob", "late", T0, false));

        ChatLogDatabase.beginRestore();
        try {
            assertThrows(IllegalStateException.class, () -> onDb(() -> mRepo.insertMessage(e)));
        } finally {
            ChatLogDatabase.endRestore();
        }

        onDb(() -> mRepo.insertMessage(e));
        assertEquals(2L, count(SERVER_A));
    }

    @Test
    public void failedSnapshot_throwsAndLeavesTheDatabaseUsable() throws Exception {
        insertRows(SERVER_A, KEPT, 2);
        File unwritable = new File(new File(mContext.getCacheDir(), "missing-dir"), "snapshot.db");

        assertThrows(IOException.class, () -> runOnDb(() -> mRepo.snapshotTo(unwritable)));

        assertFalse(unwritable.exists());
        insertRows(SERVER_A, KEPT, 1);
        assertEquals(3L, count(SERVER_A));
        assertEquals("ok", integrityCheck());
    }

    /* ---------- Helpers ---------- */

    private static String marker(String label) {
        return label + "-" + UUID.randomUUID();
    }

    private void assertNoTextOnDisk(String text) throws IOException {
        assertFalse("deleted text found in chatlogs.db", fileContains(dbFile(), text));
        assertFalse("deleted text found in chatlogs.db-wal", fileContains(walFile(), text));
    }

    /** Step 9 of BackupManager.restoreBackup(), with a plain file instead of a ZIP entry. */
    private void restoreFrom(File snapshot) throws IOException {
        ChatLogDatabase.beginRestore();
        try {
            SQLiteDatabase.deleteDatabase(dbFile());
            Files.copy(snapshot.toPath(), dbFile().toPath());
        } finally {
            ChatLogDatabase.endRestore();
        }
    }
}
