package io.mrarm.irc.storage;

import android.content.Context;
import android.database.Cursor;

import org.junit.After;
import org.junit.Before;
import org.robolectric.RuntimeEnvironment;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import io.mrarm.irc.config.AppSettings;
import io.mrarm.irc.config.ServerConfigManager;
import io.mrarm.irc.config.SettingsHelper;
import io.mrarm.irc.infrastructure.threading.FakeSchedulerProvider;
import io.mrarm.irc.protocol.dto.MessageInfo;
import io.mrarm.irc.protocol.dto.MessageSenderInfo;
import io.mrarm.irc.storage.db.ChatLogDatabase;
import io.mrarm.irc.storage.db.MessageEntity;

/**
 * Shared setup for the {@link MessageStorageRepository} tests.
 * <p>
 * The repository runs on a real, file-backed chatlogs.db in Robolectric's per-test data
 * directory: snapshots and the secure wipe work on the files themselves, so an in-memory
 * database would not exercise them. Every database call runs on a worker thread from
 * {@link FakeSchedulerProvider}, because Room refuses queries on the main looper and, under
 * Robolectric, the test thread is the main looper.
 * <p>
 * The repository, the server config manager and the settings helper are process-wide
 * singletons; they are reset by reflection before each test, and Room is closed after it.
 */
abstract class StorageTestBase {

    static final UUID SERVER_A = UUID.fromString("00000000-0000-0000-0000-00000000000a");
    static final UUID SERVER_B = UUID.fromString("00000000-0000-0000-0000-00000000000b");

    static final long MINUTE_MS = 60_000L;
    // Aligned to a minute, so offsets below 60 s stay in the same dedupe bucket
    static final long T0 = 28_000_000L * MINUTE_MS;

    // Matches no real message type: Room's "type NOT IN (:excludeTypes)" needs a non-empty list
    static final List<Integer> NO_EXCLUDED_TYPES = Collections.singletonList(Integer.MIN_VALUE);

    private static final long TIMEOUT_S = 30;

    protected Context mContext;
    protected FakeSchedulerProvider mSchedulers;
    protected MessageStorageRepository mRepo;
    private ExecutorService mDbThread;
    private long mNextTimestamp = T0;

    @FunctionalInterface
    interface DbTask {
        void run() throws Exception;
    }

    @Before
    public void setUpStorage() throws Exception {
        mContext = RuntimeEnvironment.getApplication();
        closeDatabase();
        mContext.deleteDatabase(ChatLogDatabase.FILE_NAME);

        resetSingletons();
        SettingsHelper.getInstance(mContext);
        // No automatic cleanup unless a test asks for it
        SettingsHelper.getPreferences().edit()
                .clear()
                .putLong(AppSettings.PREF_STORAGE_LIMIT_GLOBAL, -1L)
                .putLong(AppSettings.PREF_STORAGE_LIMIT_SERVER, -1L)
                .commit();

        mSchedulers = new FakeSchedulerProvider();
        mDbThread = mSchedulers.newSerialExecutor("StorageTest-db");
        mRepo = MessageStorageRepository.getInstance(mContext);
    }

    @After
    public void tearDownStorage() throws Exception {
        // Null when setUpStorage() failed early: keep its exception visible
        if (mDbThread != null) {
            mDbThread.shutdownNow();
            mDbThread.awaitTermination(TIMEOUT_S, TimeUnit.SECONDS);
        }
        closeDatabase();
        // The next test in this Robolectric sandbox must not reuse this test's Application
        resetSingletons();
    }

    /** Closes Room and drops its instance: the next access opens chatlogs.db again. */
    static void closeDatabase() {
        ChatLogDatabase.beginRestore();
        ChatLogDatabase.endRestore();
    }

    private static void resetSingletons() throws Exception {
        resetStatic(MessageStorageRepository.class, "INSTANCE");
        resetStatic(ServerConfigManager.class, "mInstance");
        resetStatic(SettingsHelper.class, "mInstance");
    }

    private static void resetStatic(Class<?> cls, String field) throws Exception {
        Field f = cls.getDeclaredField(field);
        f.setAccessible(true);
        f.set(null, null);
    }

    /* ---------- Running on the database thread ---------- */

    /** Runs {@code work} on the database thread and rethrows what it throws. */
    protected <T> T onDb(Callable<T> work) throws Exception {
        return await(mDbThread.submit(work));
    }

    protected void runOnDb(DbTask work) throws Exception {
        onDb(() -> {
            work.run();
            return null;
        });
    }

    protected static <T> T await(Future<T> future) throws Exception {
        try {
            return future.get(TIMEOUT_S, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception)
                throw (Exception) cause;
            throw new AssertionError(cause);
        }
    }

    protected ChatLogDatabase db() {
        return ChatLogDatabase.getInstance(mContext);
    }

    /* ---------- Messages ---------- */

    static MessageInfo message(String sender, String text, long timeMs, boolean playback) {
        MessageInfo.Builder b = new MessageInfo.Builder(
                new MessageSenderInfo(sender, null, null, null, null), text,
                MessageInfo.MessageType.NORMAL);
        b.setDate(new Date(timeMs));
        MessageInfo info = b.build();
        info.setPlayback(playback);
        return info;
    }

    protected long insert(UUID server, String channel, String sender, String text, long timeMs,
                          boolean playback) throws Exception {
        MessageEntity e = MessageEntity.from(server, channel, message(sender, text, timeMs, playback));
        return onDb(() -> mRepo.insertMessage(e));
    }

    /**
     * Inserts {@code count} live rows through the repository, one second apart, with texts of
     * equal length: rows of channels with names of equal length get the same estimated size.
     */
    protected List<Long> insertRows(UUID server, String channel, int count) throws Exception {
        return insertRows(server, channel, count, "msg");
    }

    protected List<Long> insertRows(UUID server, String channel, int count, String textPrefix)
            throws Exception {
        List<MessageEntity> rows = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            String text = textPrefix + "-" + String.format(Locale.ROOT, "%04d", i);
            rows.add(MessageEntity.from(server, channel, message("bob", text, mNextTimestamp, false)));
            mNextTimestamp += 1000L;
        }
        return onDb(() -> {
            List<Long> ids = new ArrayList<>(count);
            for (MessageEntity e : rows)
                ids.add(mRepo.insertMessage(e));
            return ids;
        });
    }

    /* ---------- Reads ---------- */

    protected long count(UUID server) throws Exception {
        return onDb(() -> db().messageDao().getMessageCountForServer(server));
    }

    /** Ids of the rows stored for an exact channel name, oldest first. */
    protected List<Long> ids(UUID server, String channel) throws Exception {
        return onDb(() -> {
            List<Long> ids = new ArrayList<>();
            for (MessageEntity e : db().messageDao().loadRecent(server, channel, 10_000, NO_EXCLUDED_TYPES))
                ids.add(e.id);
            Collections.sort(ids);
            return ids;
        });
    }

    protected long rowSize(long id) throws Exception {
        return onDb(() -> db().messageDao().findById(id).aproxRowSize);
    }

    protected boolean hasState(UUID server, String channel) throws Exception {
        return onDb(() -> db().conversationStateDao().get(server, channel) != null);
    }

    protected void ensureState(UUID server, String channel) throws Exception {
        runOnDb(() -> db().conversationStateDao().ensureExists(server, channel));
    }

    protected String integrityCheck() throws Exception {
        return onDb(() -> {
            try (Cursor c = db().getOpenHelper().getWritableDatabase().query("PRAGMA integrity_check")) {
                c.moveToFirst();
                return c.getString(0);
            }
        });
    }

    /* ---------- Files ---------- */

    protected File dbFile() {
        return mContext.getDatabasePath(ChatLogDatabase.FILE_NAME);
    }

    protected File walFile() {
        return new File(dbFile().getPath() + "-wal");
    }

    /** True when the UTF-8 bytes of {@code text} appear anywhere in {@code file}. */
    static boolean fileContains(File file, String text) throws IOException {
        if (!file.exists())
            return false;
        byte[] data = Files.readAllBytes(file.toPath());
        byte[] needle = text.getBytes(StandardCharsets.UTF_8);
        outer:
        for (int i = 0; i + needle.length <= data.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (data[i + j] != needle[j])
                    continue outer;
            }
            return true;
        }
        return false;
    }
}
