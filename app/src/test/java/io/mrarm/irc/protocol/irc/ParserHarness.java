package io.mrarm.irc.protocol.irc;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import io.mrarm.irc.protocol.NoSuchChannelException;
import io.mrarm.irc.protocol.ResponseCallback;
import io.mrarm.irc.protocol.ResponseErrorCallback;
import io.mrarm.irc.protocol.irc.dcc.DCCClientManager;
import io.mrarm.irc.protocol.irc.dcc.DCCServerManager;
import io.mrarm.irc.protocol.irc.handlers.ListCommandHandler;
import io.mrarm.irc.protocol.irc.handlers.MessageCommandHandler;
import io.mrarm.irc.protocol.irc.handlers.NickCommandHandler;
import io.mrarm.irc.protocol.irc.handlers.WhoisCommandHandler;

/**
 * Feeds raw IRC lines to a {@link MessageHandler} wired like a live session, without a socket.
 * <p>
 * The connection is an {@link OfflineIRCConnection}: everything a handler sends is recorded
 * instead of being queued on the send executor, so no thread starts and nothing touches the
 * network. The message sink only counts the messages it receives ({@link #sinkCalls()}), so the
 * pipeline and Room are out of the picture as well.
 */
final class ParserHarness {

    /**
     * Connection whose send methods only record the outgoing line. It overrides every send path
     * a command handler or capability can reach, so the real executor is never used.
     */
    static final class OfflineIRCConnection extends IRCConnection {

        private final List<String> sent = new ArrayList<>();

        @Override
        public void sendCommand(String command, boolean isLastArgFullLine, String... args) {
            record(command, args);
        }

        @Override
        public Future<Void> sendCommand(String command, boolean isLastArgFullLine, String[] args,
                                        ResponseCallback<Void> callback, ResponseErrorCallback errorCallback) {
            record(command, args);
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public Future<Void> sendCommandRaw(String command, ResponseCallback<Void> callback,
                                           ResponseErrorCallback errorCallback) {
            synchronized (sent) {
                sent.add(command);
            }
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public Future<Void> sendMessage(String channel, String message, boolean notice, boolean split,
                                        ResponseCallback<Void> callback, ResponseErrorCallback errorCallback) {
            synchronized (sent) {
                sent.add((notice ? "NOTICE " : "PRIVMSG ") + channel + " " + message);
            }
            return CompletableFuture.completedFuture(null);
        }

        private void record(String command, String[] args) {
            String line = (args == null || args.length == 0) ? command : command + " " + String.join(" ", args);
            synchronized (sent) {
                sent.add(line);
            }
        }

        List<String> sentSnapshot() {
            synchronized (sent) {
                return new ArrayList<>(sent);
            }
        }

    }

    /** DCC client side that ignores every offer, so no transfer starts. */
    static final class RecordingDccClientManager extends DCCClientManager {

        @Override
        public void onFileOffered(ServerConnectionData connection, MessagePrefix sender, String filename,
                                  String address, int port, long fileSize) {
        }

        @Override
        public void onFileOfferedUsingReverse(ServerConnectionData connection, MessagePrefix sender,
                                              String filename, long fileSize, int uploadId) {
        }

    }

    /** Lines fed before the line under test, so it meets a session that is already registered. */
    enum Profile {
        /** Plain registration, one channel with a NAMES list, one query, a MOTD and a WHOIS reply in progress. */
        BASIC,
        /** BASIC plus negotiated capabilities (multi-prefix, server-time, batch) and an open batch. */
        CAPS;

        List<String> preamble() {
            if (this == BASIC)
                return BASIC_LINES;
            List<String> lines = new ArrayList<>(CAPS_BEFORE);
            lines.addAll(BASIC_LINES);
            lines.addAll(CAPS_AFTER);
            return Collections.unmodifiableList(lines);
        }
    }

    private static final List<String> BASIC_LINES = Collections.unmodifiableList(Arrays.asList(
            ":irc.test 001 me :Welcome to the Test IRC Network me!u@h",
            ":irc.test 005 me CHANTYPES=#& PREFIX=(qaohv)~&@%+ CHANMODES=beI,k,l,imnpst NETWORK=Test :are supported by this server",
            ":me!u@h JOIN #chan",
            ":irc.test 332 me #chan :Preamble topic",
            ":irc.test 353 me = #chan :~me @op %half +voice plain",
            ":irc.test 366 me #chan :End of /NAMES list.",
            ":me!u@h JOIN &local",
            ":alice!a@host PRIVMSG me :query opener",
            ":irc.test 375 me :- irc.test Message of the Day -",
            ":irc.test 372 me :- hello",
            ":irc.test 376 me :End of /MOTD command.",
            ":irc.test 311 me Alice a host * :Alice Real"));

    private static final List<String> CAPS_BEFORE = Collections.unmodifiableList(Arrays.asList(
            ":irc.test CAP * LS :multi-prefix server-time batch znc.in/self-message cap-notify",
            ":irc.test CAP * ACK :multi-prefix server-time batch"));

    private static final List<String> CAPS_AFTER = Collections.singletonList(
            ":irc.test BATCH +pb znc.in/playback #chan");

    /** What a fed line did, as seen by the contract of the socket read loop. */
    enum Outcome {
        /** The line was handled without any exception. */
        OK,
        /** The handler rejected the line with an InvalidMessageException, which the read loop expects. */
        INVALID,
        /** A defect that is already known and described by an ignored test in ParserHandlersTest. */
        KNOWN_DEFECT,
        /** Any other throwable: a new defect. */
        UNEXPECTED
    }

    /**
     * Known defects, matched by the exact exception class, the message (when given) and the first
     * frames of app code in the stack, so a different failure in the same method is not mistaken
     * for the known one.
     */
    enum KnownDefect {
        // Described by ParserHandlersTest.namesPrefixWithoutMatchingModeKeepsMember. The message is
        // not compared: it is the JDK text of String.charAt.
        NAMES_PREFIX_WITHOUT_MODE(StringIndexOutOfBoundsException.class, null,
                "ModeList.get", "NamesReplyCommandHandler.handle"),
        // Described by ParserHandlersTest.capDelOfBothAliasesRemovesCapabilityOnce. The message is
        // not compared: it is the JDK text of ArrayList.remove.
        CAP_DEL_ALIASES_REMOVED_TWICE(IndexOutOfBoundsException.class, null,
                "CapabilityManager.onServerCapabilitiesRemoved", "CapCommandHandler.handle"),
        // Described by ParserHandlersTest.capAckAfterDelEnablesCapabilityAgain
        CAP_REENABLE_HANDLER_COLLISION(RuntimeException.class, "Handler registration name collision",
                "CommandHandlerList.registerHandler", "CapabilityManager.setEnabledCapabilities");

        private static final String APP_PACKAGE = "io.mrarm.irc.";

        private final Class<? extends Throwable> type;
        // Null means any message
        private final String message;
        // First app frames of the stack, innermost first, as SimpleClassName.method
        private final List<String> appFrames;

        KnownDefect(Class<? extends Throwable> type, String message, String... appFrames) {
            this.type = type;
            this.message = message;
            this.appFrames = List.of(appFrames);
        }

        private boolean matches(Throwable t) {
            if (t.getClass() != type)
                return false;
            if (message != null && !message.equals(t.getMessage()))
                return false;
            List<String> actual = new ArrayList<>(appFrames.size());
            for (StackTraceElement frame : t.getStackTrace()) {
                if (!frame.getClassName().startsWith(APP_PACKAGE))
                    continue;
                actual.add(simpleClassName(frame.getClassName()) + "." + frame.getMethodName());
                if (actual.size() == appFrames.size())
                    break;
            }
            return actual.equals(appFrames);
        }

        private static String simpleClassName(String fullName) {
            return fullName.substring(fullName.lastIndexOf('.') + 1);
        }

        /** The known defect that explains the throwable, or null when it is something new. */
        static KnownDefect match(Throwable t) {
            for (KnownDefect defect : values()) {
                if (defect.matches(t))
                    return defect;
            }
            return null;
        }
    }

    private final OfflineIRCConnection connection;
    private final MessageHandler handler;
    private final AtomicInteger sinkCalls;

    private ParserHarness(OfflineIRCConnection connection, AtomicInteger sinkCalls) {
        this.connection = connection;
        this.sinkCalls = sinkCalls;
        this.handler = new MessageHandler(connection.getServerConnectionData());
    }

    /** A connection set up like a live one, with no line fed yet. */
    static ParserHarness bare() {
        OfflineIRCConnection connection = new OfflineIRCConnection();
        ServerConnectionData data = connection.getServerConnectionData();
        data.setUserNick("me");
        data.setServerUUID(UUID.nameUUIDFromBytes("fuzz".getBytes(StandardCharsets.UTF_8)));

        // Only counts what ChannelData.addMessage hands over, so no pipeline or Room is involved
        AtomicInteger sinkCalls = new AtomicInteger();
        data.setMessageSink((roomKey, message) -> sinkCalls.incrementAndGet());

        MessageCommandHandler messageHandler = data.getCommandHandlerList().getHandler(MessageCommandHandler.class);
        messageHandler.setDCCServerManager(new DCCServerManager());
        messageHandler.setDCCClientManager(new RecordingDccClientManager());
        return new ParserHarness(connection, sinkCalls);
    }

    /** A registered session: the profile's preamble is fed and the usual user requests are pending. */
    static ParserHarness create(Profile profile) {
        ParserHarness harness = bare();
        for (String line : profile.preamble()) {
            Throwable failure = harness.feedCatching(line);
            if (failure != null) {
                throw new AssertionError("Preamble line of profile " + profile + " failed: "
                        + IrcLineFuzzer.toJavaLiteral(line) + " -> " + failure, failure);
            }
        }
        harness.addPendingRequests();
        return harness;
    }

    // The state after the user typed /nick, /whois and /list: each handler holds a pending request,
    // so the matching replies and errors take their normal path instead of being rejected.
    private void addPendingRequests() {
        ServerConnectionData data = data();
        CommandHandlerList list = data.getCommandHandlerList();
        NickCommandHandler nickHandler = list.getHandler(NickCommandHandler.class);
        nickHandler.onRequested("newnick", null, (n, c, m) -> {
        });
        WhoisCommandHandler whoisHandler = list.getHandler(WhoisCommandHandler.class);
        whoisHandler.onRequested("alice", null, (n, c, m) -> {
        });
        ListCommandHandler listHandler = list.getHandler(ListCommandHandler.class);
        listHandler.addRequest(data, null, null, null);
    }

    void feed(String line) throws InvalidMessageException {
        handler.handleLine(line);
    }

    /** Feeds the line and returns whatever it threw, or null. */
    Throwable feedCatching(String line) {
        try {
            handler.handleLine(line);
            return null;
        } catch (Throwable t) {
            return t;
        }
    }

    ServerConnectionData data() {
        return connection.getServerConnectionData();
    }

    ChannelData channel(String name) {
        try {
            return data().getJoinedChannelData(name);
        } catch (NoSuchChannelException e) {
            throw new AssertionError("Channel not joined: " + name, e);
        }
    }

    /** The user id the session assigned (or assigns now) to the nick. */
    UUID uuid(String nick) {
        return data().getUserInfoApi().resolveUserSync(nick, null, null);
    }

    /** Lines the handlers tried to send, in order. */
    List<String> sent() {
        return connection.sentSnapshot();
    }

    /** How many messages reached the message sink so far. */
    int sinkCalls() {
        return sinkCalls.get();
    }

    static Outcome classify(Throwable t) {
        if (t == null)
            return Outcome.OK;
        if (t instanceof InvalidMessageException)
            return Outcome.INVALID;
        if (KnownDefect.match(t) != null)
            return Outcome.KNOWN_DEFECT;
        return Outcome.UNEXPECTED;
    }

}
