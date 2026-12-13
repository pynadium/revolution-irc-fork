package io.mrarm.irc.storage;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.database.Cursor;

import org.junit.Ignore;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.SQLiteMode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;

import io.mrarm.irc.config.AppSettings;
import io.mrarm.irc.config.SettingsHelper;
import io.mrarm.irc.protocol.dto.MessageInfo;
import io.mrarm.irc.protocol.dto.MessageList;
import io.mrarm.irc.storage.db.MessageEntity;

/**
 * Playback dedupe, storage quota and history clearing of {@link MessageStorageRepository}, on a
 * real chatlogs.db (see {@link StorageTestBase}).
 * <p>
 * Quota tests use rows of equal estimated size: channel names of equal length ("#chan",
 * "alice"), the same sender and texts of equal length. Sizes are then counted in rows.
 * <p>
 * Tests marked {@code @Ignore} describe the intended behaviour of known defects. They are
 * enabled when the defect is fixed.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, application = Application.class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
public class MessageStorageRepositoryTest extends StorageTestBase {

    private static final String CHANNEL = "#chan";
    private static final String PRIVATE = "alice";

    /* ---------- Playback dedupe ---------- */

    @Test
    public void playbackLineReplayed_reusesTheStoredRow() throws Exception {
        long first = insert(SERVER_A, CHANNEL, "alice", "hello", T0 + 5_000, true);
        long second = insert(SERVER_A, CHANNEL, "alice", "hello", T0 + 5_000, true);

        assertEquals(first, second);
        assertEquals(1L, count(SERVER_A));
    }

    @Test
    public void playbackDedupe_ignoresLeadingAndTrailingWhitespace() throws Exception {
        long first = insert(SERVER_A, CHANNEL, "alice", "hello", T0, true);
        long second = insert(SERVER_A, CHANNEL, "alice ", "  hello ", T0, true);

        assertEquals(first, second);
        assertEquals(1L, count(SERVER_A));
    }

    @Test
    public void liveDuplicates_areStoredTwice() throws Exception {
        long first = insert(SERVER_A, CHANNEL, "alice", "hello", T0, false);
        long second = insert(SERVER_A, CHANNEL, "alice", "hello", T0, false);

        assertNotEquals(first, second);
        assertEquals(2L, count(SERVER_A));
    }

    @Test
    public void playbackDedupe_isPerServerAndPerChannel() throws Exception {
        long a = insert(SERVER_A, CHANNEL, "alice", "hello", T0, true);
        long otherChannel = insert(SERVER_A, "#other", "alice", "hello", T0, true);
        long otherServer = insert(SERVER_B, CHANNEL, "alice", "hello", T0, true);

        assertEquals(3, new HashSet<>(Arrays.asList(a, otherChannel, otherServer)).size());
        assertEquals(2L, count(SERVER_A));
        assertEquals(1L, count(SERVER_B));
    }

    @Test
    public void playbackLineInTheNextMinute_isStoredSeparately() throws Exception {
        long first = insert(SERVER_A, CHANNEL, "alice", "hello", T0 + 59_999, true);
        long second = insert(SERVER_A, CHANNEL, "alice", "hello", T0 + MINUTE_MS, true);

        assertNotEquals(first, second);
        assertEquals(2L, count(SERVER_A));
    }

    // The dedupe key drops everything below the minute, so two lines that really were
    // sent twice in the same minute collapse into one row.
    @Ignore("S19: playback dedupe key uses (sender, text, minute)")
    @Test
    public void identicalPlaybackLinesAtDifferentTimesInTheSameMinute_areBothKept() throws Exception {
        long first = insert(SERVER_A, CHANNEL, "alice", "ok", T0 + 1_000, true);
        long second = insert(SERVER_A, CHANNEL, "alice", "ok", T0 + 30_000, true);

        assertNotEquals(first, second);
        assertEquals(2L, count(SERVER_A));
    }

    // Live rows get no dedupe key, so a line seen live and then replayed by ZNC with
    // the same server time is stored twice.
    @Ignore("S19: live rows never dedupe against ZNC playback")
    @Test
    public void playbackReplayOfALiveLine_reusesTheLiveRow() throws Exception {
        long live = insert(SERVER_A, CHANNEL, "alice", "hello", T0 + 5_000, false);
        long replay = insert(SERVER_A, CHANNEL, "alice", "hello", T0 + 5_000, true);

        assertEquals(live, replay);
        assertEquals(1L, count(SERVER_A));
    }

    /* ---------- Quota: manual enforcement ---------- */

    @Test
    public void serverLimit_deletesOldestChannelRowsBeforePrivateRows() throws Exception {
        List<Long> priv = insertRows(SERVER_A, PRIVATE, 2);
        List<Long> chan = insertRows(SERVER_A, CHANNEL, 5);
        long size = rowSize(chan.get(0));
        assertEquals(size, rowSize(priv.get(0)));

        MessageStorageRepository.CleanupResult r =
                onDb(() -> mRepo.enforceServerLimit(SERVER_A, 4 * size));

        assertEquals(3, r.rowsDeleted);
        assertEquals(3 * size, r.bytesFreed);
        assertEquals(priv, ids(SERVER_A, PRIVATE));
        assertEquals(chan.subList(3, 5), ids(SERVER_A, CHANNEL));
    }

    @Test
    public void serverLimit_fallsBackToOldestPrivateRowsWhenNoChannelRowIsLeft() throws Exception {
        List<Long> priv = insertRows(SERVER_A, PRIVATE, 2);
        insertRows(SERVER_A, CHANNEL, 2);
        long size = rowSize(priv.get(0));

        MessageStorageRepository.CleanupResult r =
                onDb(() -> mRepo.enforceServerLimit(SERVER_A, size));

        assertEquals(3, r.rowsDeleted);
        assertEquals(Collections.emptyList(), ids(SERVER_A, CHANNEL));
        assertEquals(priv.subList(1, 2), ids(SERVER_A, PRIVATE));
    }

    @Test
    public void serverLimit_leavesOtherServersUntouched() throws Exception {
        insertRows(SERVER_A, CHANNEL, 3);
        List<Long> other = insertRows(SERVER_B, CHANNEL, 3);

        MessageStorageRepository.CleanupResult r = onDb(() -> mRepo.enforceServerLimit(SERVER_A, 0));

        assertEquals(3, r.rowsDeleted);
        assertEquals(0L, count(SERVER_A));
        assertEquals(other, ids(SERVER_B, CHANNEL));
    }

    @Test
    public void serverLimit_atOrUnderTheLimit_deletesNothing() throws Exception {
        List<Long> chan = insertRows(SERVER_A, CHANNEL, 3);
        long usage = 3 * rowSize(chan.get(0));

        MessageStorageRepository.CleanupResult r = onDb(() -> mRepo.enforceServerLimit(SERVER_A, usage));

        assertEquals(0, r.rowsDeleted);
        assertEquals(0L, r.bytesFreed);
        assertEquals(3L, count(SERVER_A));
    }

    @Test
    public void negativeLimitOrMissingServer_isANoOp() throws Exception {
        insertRows(SERVER_A, CHANNEL, 3);

        assertEquals(0, onDb(() -> mRepo.enforceServerLimit(SERVER_A, -1)).rowsDeleted);
        assertEquals(0, onDb(() -> mRepo.enforceServerLimit(null, 0)).rowsDeleted);
        assertEquals(0, onDb(() -> mRepo.enforceGlobalLimit(-1)).rowsDeleted);
        assertEquals(3L, count(SERVER_A));
    }

    @Test
    public void globalLimit_deletesTheOldestChannelRowsAcrossServers() throws Exception {
        List<Long> aChan = insertRows(SERVER_A, CHANNEL, 2);
        List<Long> bPriv = insertRows(SERVER_B, PRIVATE, 1);
        List<Long> bChan = insertRows(SERVER_B, CHANNEL, 2);
        long size = rowSize(aChan.get(0));

        MessageStorageRepository.CleanupResult r = onDb(() -> mRepo.enforceGlobalLimit(3 * size));

        assertEquals(2, r.rowsDeleted);
        assertEquals(0L, count(SERVER_A));
        assertEquals(bPriv, ids(SERVER_B, PRIVATE));
        assertEquals(bChan, ids(SERVER_B, CHANNEL));
    }

    /* ---------- Quota: automatic cleanup on insert ---------- */

    @Test
    public void autoCleanup_runsEvery500InsertsAndTrimsToTheGlobalLimit() throws Exception {
        List<Long> all = new ArrayList<>(insertRows(SERVER_A, CHANNEL, 1));
        long size = rowSize(all.get(0));
        setGlobalLimit(100 * size);

        all.addAll(insertRows(SERVER_A, CHANNEL, 498));
        assertEquals("no check before the 500th insert", 499L, count(SERVER_A));

        all.addAll(insertRows(SERVER_A, CHANNEL, 1));

        assertEquals(100L, count(SERVER_A));
        assertEquals(all.subList(400, 500), ids(SERVER_A, CHANNEL));
    }

    @Test
    public void autoCleanup_withinTheTenPercentMargin_keepsEveryRow() throws Exception {
        List<Long> first = insertRows(SERVER_A, CHANNEL, 1);
        // 500 rows are below 110% of 460 rows
        setGlobalLimit(460 * rowSize(first.get(0)));

        insertRows(SERVER_A, CHANNEL, 499);

        assertEquals(500L, count(SERVER_A));
    }

    private static void setGlobalLimit(long bytes) {
        SettingsHelper.getPreferences().edit()
                .putLong(AppSettings.PREF_STORAGE_LIMIT_GLOBAL, bytes)
                .commit();
    }

    // The (serverId, channel, id) index uses BINARY collation, so a NOCASE comparison on
    // channel can only use it for serverId and filters the channel row by row.
    @Ignore("S17: no index matches channel = ? COLLATE NOCASE (storage v2 migration)")
    @Test
    public void caseInsensitiveChannelLookup_usesAnIndexOnTheChannel() throws Exception {
        String plan = onDb(() -> {
            StringBuilder sb = new StringBuilder();
            try (Cursor c = db().getOpenHelper().getWritableDatabase().query(
                    "EXPLAIN QUERY PLAN SELECT id FROM messages_logs"
                            + " WHERE serverId = ? AND channel = ? COLLATE NOCASE",
                    new Object[]{SERVER_A.toString(), CHANNEL})) {
                int detail = c.getColumnIndexOrThrow("detail");
                while (c.moveToNext())
                    sb.append(c.getString(detail)).append('\n');
            }
            return sb.toString();
        });

        assertTrue(plan, plan.contains("channel=?"));
    }

    /* ---------- Clearing history ---------- */

    @Test
    public void deleteLogsForChannel_removesThatChannelAndItsStateOnly() throws Exception {
        insertRows(SERVER_A, "#a", 2);
        List<Long> otherChannel = insertRows(SERVER_A, "#b", 1);
        List<Long> otherServer = insertRows(SERVER_B, "#a", 1);
        ensureState(SERVER_A, "#a");
        ensureState(SERVER_A, "#b");
        ensureState(SERVER_B, "#a");

        runOnDb(() -> mRepo.deleteLogsForChannel(SERVER_A, "#a"));

        assertEquals(Collections.emptyList(), ids(SERVER_A, "#a"));
        assertFalse(hasState(SERVER_A, "#a"));
        assertEquals(otherChannel, ids(SERVER_A, "#b"));
        assertTrue(hasState(SERVER_A, "#b"));
        assertEquals(otherServer, ids(SERVER_B, "#a"));
        assertTrue(hasState(SERVER_B, "#a"));
    }

    @Test
    public void deleteLogsForChannel_matchesTheChannelNameCaseInsensitively() throws Exception {
        // DM rows written before channel names were lowercased keep the contact's casing
        insertRows(SERVER_A, "Alice", 1);
        insertRows(SERVER_A, "alice", 1);
        ensureState(SERVER_A, "Alice");

        runOnDb(() -> mRepo.deleteLogsForChannel(SERVER_A, "alice"));

        assertEquals(0L, count(SERVER_A));
        assertFalse(hasState(SERVER_A, "Alice"));
    }

    @Test
    public void deleteLogsForServer_removesThatServerAndItsStateOnly() throws Exception {
        insertRows(SERVER_A, "#a", 2);
        insertRows(SERVER_A, "#b", 1);
        List<Long> other = insertRows(SERVER_B, "#a", 2);
        ensureState(SERVER_A, "#a");
        ensureState(SERVER_B, "#a");

        runOnDb(() -> mRepo.deleteLogsForServer(SERVER_A));

        assertEquals(0L, count(SERVER_A));
        assertFalse(hasState(SERVER_A, "#a"));
        assertEquals(other, ids(SERVER_B, "#a"));
        assertTrue(hasState(SERVER_B, "#a"));
    }

    @Test
    public void deleteAllLogs_emptiesMessagesAndConversationState() throws Exception {
        insertRows(SERVER_A, "#a", 2);
        insertRows(SERVER_B, "#b", 2);
        ensureState(SERVER_A, "#a");
        ensureState(SERVER_B, "#b");

        runOnDb(() -> mRepo.deleteAllLogs());

        assertEquals(0L, count(SERVER_A));
        assertEquals(0L, count(SERVER_B));
        assertFalse(hasState(SERVER_A, "#a"));
        assertFalse(hasState(SERVER_B, "#b"));
    }

    @Test
    public void deleteMessages_removesOnlyTheGivenIds() throws Exception {
        List<Long> rows = insertRows(SERVER_A, CHANNEL, 3);

        runOnDb(() -> mRepo.deleteMessages(Arrays.asList(rows.get(0), rows.get(2))));
        runOnDb(() -> mRepo.deleteMessages(Collections.emptyList()));
        runOnDb(() -> mRepo.deleteMessages(null));

        assertEquals(rows.subList(1, 2), ids(SERVER_A, CHANNEL));
    }

    @Test
    public void rowWithoutExtras_readsAsAPlainMessage() {
        // Rows half-wiped by the old two-step delete kept their type but lost extra_json
        MessageInfo.MessageType[] needExtras = {
                MessageInfo.MessageType.NICK_CHANGE,
                MessageInfo.MessageType.KICK,
                MessageInfo.MessageType.MODE,
                MessageInfo.MessageType.TOPIC_WHOTIME
        };
        List<MessageEntity> rows = new ArrayList<>();
        for (int i = 0; i < needExtras.length; i++) {
            MessageEntity e = MessageEntity.from(SERVER_A, CHANNEL,
                    message("alice", "text-" + i, T0 + i * 1000L, false));
            e.id = i + 1;
            e.type = needExtras[i].asInt();
            e.extraJson = null;
            rows.add(e);
        }

        MessageList list = mRepo.toMessageListFromRoom(rows);

        assertEquals(needExtras.length, list.getMessages().size());
        for (int i = 0; i < needExtras.length; i++) {
            MessageInfo info = list.getMessages().get(i);
            assertEquals(MessageInfo.MessageType.NORMAL, info.getType());
            assertEquals("text-" + i, info.getMessage());
        }
    }

    @Test
    public void toMessageListFromRoom_null_isAnEmptyList() {
        MessageList list = mRepo.toMessageListFromRoom(null);

        assertTrue(list.getMessages().isEmpty());
        assertTrue(list.getMessageIds().isEmpty());
    }

    @Test
    public void clearedChannel_acceptsNewMessages() throws Exception {
        insertRows(SERVER_A, CHANNEL, 2);
        runOnDb(() -> mRepo.deleteLogsForChannel(SERVER_A, CHANNEL));

        List<Long> fresh = insertRows(SERVER_A, CHANNEL, 1);

        assertEquals(fresh, ids(SERVER_A, CHANNEL));
        assertEquals("ok", integrityCheck());
    }
}
