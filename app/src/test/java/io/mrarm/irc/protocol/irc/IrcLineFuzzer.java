package io.mrarm.irc.protocol.irc;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

/**
 * Seed lines and mutation operators for {@link MessageHandlerFuzzTest}.
 * <p>
 * Everything is deterministic: a mutation or a random line is a pure function of the
 * {@link Random} it gets, and the test derives that generator from {@link #rngSeed}. A failure
 * report therefore carries enough to rebuild the exact line.
 */
final class IrcLineFuzzer {

    static final long BASE_SEED = 20261213L;
    static final int RANDOM_MUTATIONS_PER_SEED = 100;
    static final int GARBAGE_LINES = 1500;
    static final int SEQUENCES = 150;
    static final int LINES_PER_SEQUENCE = 25;
    static final int TARGETED_MUTATIONS_PER_LINE = 100;

    /**
     * Stand-ins for the family in {@link #rngSeedForTag}, kept above the number of families. The
     * targeted scripts use TARGETED_TAG plus the script index, so the range after it is theirs.
     */
    static final long GARBAGE_TAG = 1001L;
    static final long SEQUENCE_TAG = 1002L;
    static final long TARGETED_TAG = 2000L;

    private static final int MAX_LONGIFY_INPUT = 10_000;
    // Stacked operators can still grow a line; this keeps a mutated line to a size the handlers see in practice
    private static final int MAX_LINE_LENGTH = 20_000;

    /**
     * Multi-line scripts that walk the known defects step by step. A defect needs state left by
     * earlier lines (a PREFIX list, an enabled capability), which the single-line fuzz cannot build.
     * The targeted fuzz mutates one line of a script at a time and keeps the others.
     */
    static final List<List<String>> TARGETED_SCRIPTS = List.of(
            // NAMES prefix with no matching mode: one mode, two prefix characters
            List.of(":irc.test 005 me PREFIX=(o)@+ :are supported",
                    ":irc.test 353 me = #chan :+bob",
                    ":irc.test 366 me #chan :End of /NAMES list."),
            // The same with several modes and a longer prefix list
            List.of(":irc.test 005 me PREFIX=(ov)@+%~ :are supported",
                    ":irc.test 353 me = #chan :~%alice @+bob",
                    ":irc.test 366 me #chan :End of /NAMES list."),
            // NAMES with multi-prefix enabled and several prefix characters per nick
            List.of(":irc.test CAP * ACK :multi-prefix",
                    ":irc.test 353 me = #chan :@+~x %y",
                    ":irc.test 366 me #chan :End of /NAMES list."),
            // A capability enabled again after CAP DEL
            List.of(":irc.test CAP * ACK :batch",
                    ":irc.test CAP me DEL :batch",
                    ":irc.test CAP * ACK :batch"),
            // CAP DEL naming both aliases of one capability
            List.of(":irc.test CAP * ACK :server-time batch",
                    ":irc.test CAP me DEL :batch znc.in/batch"),
            // The full negotiation: LS, NEW, ACK of the alias, then DEL of several capabilities
            List.of(":irc.test CAP * LS :multi-prefix server-time batch",
                    ":irc.test CAP me NEW :batch znc.in/batch",
                    ":irc.test CAP * ACK :znc.in/batch",
                    ":irc.test CAP me DEL :server-time znc.in/server-time-iso batch"));

    private IrcLineFuzzer() {
    }

    /** What the seed is expected to do when fed to a fresh session. */
    enum Expect {
        OK,
        INVALID,
        /** OK once capabilities are negotiated, INVALID on a plain session. */
        OK_WITH_CAPS
    }

    record Seed(String line, Expect expect) {
    }

    record Mutation(String line, String description) {
    }

    enum Family {
        TOKENIZER(
                ok("@time=2026-01-02T03:04:05.678Z;msgid=abc\\:def\\s\\\\x;+draft/reply=1;flag :alice!a@host PRIVMSG #chan :hello world"),
                ok("@time=2026-01-02T03:04:05Z :alice!a@host NOTICE #chan :no millis"),
                ok("@time=yesterday :alice!a@host PRIVMSG #chan :bad time"),
                ok("@a=trailing\\ :alice!a@host PRIVMSG #chan :lone backslash"),
                invalid(":irc.test 999 me :unknown numeric"),
                invalid("@+typing=active :alice!a@host TAGMSG #chan"),
                invalid(":alice!a@host  PRIVMSG  #chan  :double spaces")),
        REGISTRATION(
                ok(":irc.test 001 me :Welcome to the Test IRC Network me!u@h"),
                ok(":irc.test 004 me irc.test ircd-1.0 iowx bklmnopstv bklov"),
                ok(":irc.test 005 me CHANTYPES=#& PREFIX=(qaohv)~&@%+ CHANMODES=beI,k,l,imnpst NETWORK=Test -EXCEPTS :are supported by this server"),
                ok(":irc.test 005 me PREFIX=(ov)@+ CHANTYPES=# CHANMODES=b,k,l,mnt :are supported"),
                ok(":irc.test 010 me other.test 6697 :Please use this server"),
                invalid(":irc.test 372 me :- stray line"),
                ok(":irc.test 376 me :End of /MOTD command."),
                ok(":irc.test 422 me :MOTD File is missing")),
        MEMBERSHIP(
                ok(":alice!a@host JOIN #chan"),
                ok(":alice!a@host JOIN #chan alice_acct :Alice Real"),
                ok(":me!u@h JOIN :#new,&other"),
                ok(":voice!v@h PART #chan :bye"),
                invalid(":me!u@h PART &local :leaving"),
                ok(":plain!p@h QUIT :Quit: bye"),
                ok(":op!o@h KICK #chan plain :behave"),
                invalid(":op!o@h KICK #chan me :out"),
                ok(":voice!v@h NICK :voice2"),
                ok(":me!u@h NICK newme"),
                ok(":irc.test 353 me @ #chan :@+multi ~&@%+all"),
                ok(":irc.test 353 me #chan :nosymbol"),
                ok(":irc.test 366 me #chan :End of /NAMES list."),
                ok(":irc.test 433 me newnick :Nickname is already in use"),
                invalid(":irc.test 432 me bad*nick :Erroneous nickname")),
        MODE(
                ok(":op!o@h MODE #chan +ov-v+beI-k+l-l+mnt plain voice voice *!*@bad *!*@ex *!*@inv key 50"),
                ok(":op!o@h MODE #chan -o+qa me plain plain"),
                ok(":irc.test 324 me #chan +ntl 50"),
                ok(":me!u@h MODE me +iw"),
                ok("MODE #chan +m"),
                ok(":op!o@h MODE #chan +h half")),
        TOPIC(
                ok(":irc.test 332 me #chan :The topic"),
                ok(":irc.test 333 me #chan alice!a@host 1700000000"),
                ok(":alice!a@host TOPIC #chan :new topic"),
                ok(":irc.test 331 me #chan :No topic is set")),
        MESSAGES(
                ok(":alice!a@host PRIVMSG me :hi in query"),
                ok(":alice!a@host PRIVMSG #chan :\u0001ACTION waves\u0001"),
                ok(":alice!a@host PRIVMSG me :\u0001VERSION\u0001"),
                ok(":alice!a@host PRIVMSG me :\u0001PING 12345\u0001"),
                ok(":alice!a@host NOTICE me :\u0001PING 12345\u0001"),
                ok(":alice!a@host PRIVMSG me :\u0001DCC SEND file.txt 2130706433 5000 1024\u0001"),
                ok(":alice!a@host PRIVMSG me :\u0001DCC SEND \"my file.txt\" 2130706433 0 1024 7\u0001"),
                ok(":alice!a@host PRIVMSG me :\u0001DCC SEND file.txt 2130706433 5000 1024 7\u0001"),
                ok(":alice!a@host PRIVMSG me :\u0001DCC RESUME file.txt 5000 512\u0001"),
                ok(":alice!a@host PRIVMSG me :low\u0010ndequote\u0010\u0010 and \u0001ACTION x\\ay\u0001 tail"),
                ok(":irc.test NOTICE * :*** Looking up your hostname"),
                ok("NOTICE AUTH :*** no prefix"),
                ok(":alice!a@host PRIVMSG #chan,me,#nojoin :multi target")),
        WHOIS_LIST(
                ok(":irc.test 312 me Alice irc.test :Test server"),
                ok(":irc.test 313 me Alice :is an IRC operator"),
                ok(":irc.test 317 me Alice 42 1700000000 :seconds idle, signon time"),
                ok(":irc.test 319 me Alice :@#chan +#other"),
                ok(":irc.test 330 me Alice alice_acct :is logged in as"),
                ok(":irc.test 301 me Alice :gone fishing"),
                ok(":irc.test 671 me Alice :is using a secure connection"),
                ok(":irc.test 318 me Alice :End of /WHOIS list."),
                ok(":irc.test 401 me alice :No such nick"),
                ok(":irc.test 321 me Channel :Users Name"),
                ok(":irc.test 322 me #chan 42 :topic here"),
                ok(":irc.test 323 me :End of /LIST")),
        CAP_MISC(
                ok(":irc.test CAP * LS * :multi-prefix sasl=PLAIN,EXTERNAL"),
                ok(":irc.test CAP * LS :server-time batch znc.in/self-message cap-notify"),
                ok(":irc.test CAP me ACK :multi-prefix server-time batch"),
                invalid(":irc.test CAP me NAK :sasl"),
                ok(":irc.test CAP me NEW :away-notify batch"),
                ok(":irc.test CAP me DEL :server-time"),
                ok("@batch=pb :alice!a@host PRIVMSG #chan :inside batch"),
                okWithCaps(":irc.test BATCH -pb"),
                okWithCaps(":irc.test BATCH +nested chathistory #chan"),
                ok("PING :irc.test"),
                ok(":irc.test PONG irc.test :abc-123"),
                invalid("ERROR :Closing Link: me (Quit)"));

        private final List<Seed> seeds;

        Family(Seed... seeds) {
            this.seeds = List.of(seeds);
        }

        List<Seed> seeds() {
            return seeds;
        }
    }

    private static Seed ok(String line) {
        return new Seed(line, Expect.OK);
    }

    private static Seed invalid(String line) {
        return new Seed(line, Expect.INVALID);
    }

    private static Seed okWithCaps(String line) {
        return new Seed(line, Expect.OK_WITH_CAPS);
    }

    static List<Seed> allSeeds() {
        List<Seed> all = new ArrayList<>();
        for (Family family : Family.values())
            all.addAll(family.seeds());
        return Collections.unmodifiableList(all);
    }

    // Values that sit on the edge of what the handlers parse: separators, numeric limits, escapes,
    // non-ASCII text, lone surrogates, ISUPPORT and capability keywords, mode strings and tag shapes.
    private static final String[] INTERESTING = {
            "", ":", "::", "-", "+", "*", "=", "@", "#", "&", "!", ",", ",,",
            "-1", "0", "65536", "-2147483649", "2147483648", "9223372036854775808", "-9223372036854775808",
            "99999999999999999999", "1e3", "NaN", "0x10", "\u0000", "\u0001", "\u0010", "\\", "\\\\s",
            codePointString(0xE9, 0x4E2D, 0x6587), codePointString(0x1F600), "\uD800",
            "PREFIX=", "PREFIX=(", "PREFIX=(ov)", "PREFIX=(o)@+", "PREFIX=(qaohv)@+", "PREFIX=@+%", "-PREFIX",
            "CHANMODES=", "CHANMODES=a,b", "CHANMODES=,,,", "CHANTYPES=", "CHANTYPES=!",
            "batch", "znc.in/batch", "server-time", "znc.in/server-time-iso", "multi-prefix", "sasl",
            "LS", "ACK", "DEL", "NEW", "NAK", "+o", "-o", "+b", "+l", "-l", "+k", "-k", "+ov-v",
            "+ooooooooooooooooooooooooooooooo", "+y", "#chan", "&local", "#nojoin", "me", "alice",
            "@time=", "@time=bad", "@batch=pb", "~&@%+", "@+", "\u0001DCC SEND", "\u0001ACTION", "\"", "\"a b\""
    };

    private static final char[] CHARS = {
            ' ', ':', '@', '!', ';', '=', '\\', ',', '#', '+', '-', '*', '"', '\u0000', '\u0001', '\u0010',
            '\r', '\n', (char) 0xE9, (char) 0xFFFF
    };

    private static final String[] COMMANDS = {
            "PRIVMSG", "NOTICE", "MODE", "JOIN", "PART", "QUIT", "KICK", "NICK", "TOPIC", "CAP", "BATCH", "PING",
            "PONG", "001", "004", "005", "010", "301", "311", "312", "317", "318", "319", "321", "322", "323",
            "324", "330", "331", "332", "333", "353", "366", "372", "375", "376", "401", "422", "431", "432", "433"
    };

    private static final String[] RANDOM_PREFIXES = {"alice!a@host", "irc.test", "me!u@h", "op!o@h", ""};

    private static final String RANDOM_ALPHABET = " :@!#&;=,\\+-*~%0123456789abcdefABCDEFxyz\u0001\u0010" + (char) 0xE9;

    private static final String[] OPERATOR_NAMES = {
            "DROP_TOKEN", "DUP_TOKEN", "REPLACE_TOKEN", "SWAP_TOKENS", "REPEAT_SEPARATOR", "INSERT_CHAR",
            "DELETE_CHAR", "TRUNCATE", "PREFIX_MANGLE", "SPLICE", "LONGIFY", "INSERT_INTERESTING", "COLON_MANGLE"
    };

    /** Seed for the generator of one mutation, so the line can be rebuilt on its own. */
    static long rngSeed(Family family, int i, ParserHarness.Profile profile) {
        return rngSeedForTag(family.ordinal(), i, profile);
    }

    /**
     * Same as {@link #rngSeed} for inputs that belong to no family (garbage lines, sequences,
     * targeted scripts). The reported seed is the mixed value, so it reproduces the line as is.
     */
    static long rngSeedForTag(long tag, int i, ParserHarness.Profile profile) {
        return mix(BASE_SEED ^ (tag * 1_000_003L) ^ (i * 7_919L) ^ (profile.ordinal() * 104_729L));
    }

    // SplitMix64 finalizer: the XOR of small multiples above leaves seeds that differ in few bits,
    // and java.util.Random starts out correlated for such seeds
    static long mix(long z) {
        z += 0x9e3779b97f4a7c15L;
        z = (z ^ (z >>> 30)) * 0xbf58476d1ce4e5b9L;
        z = (z ^ (z >>> 27)) * 0x94d049bb133111ebL;
        return z ^ (z >>> 31);
    }

    /** Applies one to three random operators to the seed line. */
    static Mutation mutate(String seed, Random rnd, List<String> donors) {
        String line = seed;
        int operators = 1 + rnd.nextInt(3);
        StringBuilder description = new StringBuilder();
        for (int n = 0; n < operators; n++) {
            int operator = rnd.nextInt(OPERATOR_NAMES.length);
            line = apply(operator, line, rnd, donors);
            if (line.length() > MAX_LINE_LENGTH)
                line = line.substring(0, MAX_LINE_LENGTH);
            if (n > 0)
                description.append(", ");
            description.append(OPERATOR_NAMES[operator]);
        }
        return new Mutation(line, description.toString());
    }

    // An operator that cannot apply (empty line, no token to pick) returns the line unchanged.
    private static String apply(int operator, String line, Random rnd, List<String> donors) {
        List<String> tokens = new ArrayList<>(List.of(line.split(" ", -1)));
        switch (operator) {
            case 0: { // DROP_TOKEN
                if (tokens.isEmpty())
                    return line;
                tokens.remove(rnd.nextInt(tokens.size()));
                return String.join(" ", tokens);
            }
            case 1: { // DUP_TOKEN
                if (tokens.isEmpty())
                    return line;
                int i = rnd.nextInt(tokens.size());
                tokens.add(i, tokens.get(i));
                return String.join(" ", tokens);
            }
            case 2: { // REPLACE_TOKEN
                if (tokens.isEmpty())
                    return line;
                tokens.set(rnd.nextInt(tokens.size()), randomInteresting(rnd));
                return String.join(" ", tokens);
            }
            case 3: { // SWAP_TOKENS
                if (tokens.size() < 2)
                    return line;
                Collections.swap(tokens, rnd.nextInt(tokens.size()), rnd.nextInt(tokens.size()));
                return String.join(" ", tokens);
            }
            case 4: { // REPEAT_SEPARATOR
                List<Integer> spaces = new ArrayList<>();
                for (int i = 0; i < line.length(); i++) {
                    if (line.charAt(i) == ' ')
                        spaces.add(i);
                }
                if (spaces.isEmpty()) {
                    int at = rnd.nextInt(line.length() + 1);
                    return line.substring(0, at) + " " + line.substring(at);
                }
                int at = spaces.get(rnd.nextInt(spaces.size()));
                return line.substring(0, at) + " ".repeat(2 + rnd.nextInt(3)) + line.substring(at + 1);
            }
            case 5: { // INSERT_CHAR
                int at = rnd.nextInt(line.length() + 1);
                return line.substring(0, at) + CHARS[rnd.nextInt(CHARS.length)] + line.substring(at);
            }
            case 6: { // DELETE_CHAR
                if (line.isEmpty())
                    return line;
                int at = rnd.nextInt(line.length());
                return line.substring(0, at) + line.substring(at + 1);
            }
            case 7: { // TRUNCATE
                String cut = line.substring(0, rnd.nextInt(line.length() + 1));
                return rnd.nextBoolean() ? cut + " " : cut;
            }
            case 8: // PREFIX_MANGLE
                return mangleStart(line, rnd);
            case 9: { // SPLICE
                if (donors.isEmpty())
                    return line;
                String[] donorTokens = donors.get(rnd.nextInt(donors.size())).split(" ", -1);
                int keep = rnd.nextInt(tokens.size() + 1);
                int from = rnd.nextInt(donorTokens.length + 1);
                List<String> spliced = new ArrayList<>(tokens.subList(0, keep));
                for (int i = from; i < donorTokens.length; i++)
                    spliced.add(donorTokens[i]);
                return String.join(" ", spliced);
            }
            case 10: { // LONGIFY
                // Stacked LONGIFY operators multiply the size, so an already long line is left alone
                if (line.length() > MAX_LONGIFY_INPUT)
                    return line;
                if (rnd.nextBoolean() || tokens.isEmpty())
                    return line + " " + "x".repeat(300 + rnd.nextInt(4000));
                int i = rnd.nextInt(tokens.size());
                tokens.set(i, String.join(" ", Collections.nCopies(50 + rnd.nextInt(450), tokens.get(i))));
                return String.join(" ", tokens);
            }
            case 11: { // INSERT_INTERESTING
                tokens.add(rnd.nextInt(tokens.size() + 1), randomInteresting(rnd));
                return String.join(" ", tokens);
            }
            case 12: { // COLON_MANGLE
                int colon = line.indexOf(" :");
                if (colon != -1)
                    return line.substring(0, colon) + " " + line.substring(colon + 2);
                if (tokens.isEmpty())
                    return line;
                int i = rnd.nextInt(tokens.size());
                tokens.set(i, ":" + tokens.get(i));
                return String.join(" ", tokens);
            }
            default:
                return line;
        }
    }

    // Damages the part of the line the tokenizer reads first: tag block and source prefix.
    private static String mangleStart(String line, Random rnd) {
        switch (rnd.nextInt(8)) {
            case 0:
                return "@" + line;
            case 1:
                return "@;" + line;
            case 2:
                return "@a=\\ " + line;
            case 3:
                return ": " + line;
            case 4:
                return ":" + line;
            case 5:
                return line.startsWith(":") ? line.substring(1) : line;
            case 6:
                return line.replace("!", "");
            default:
                return line.replaceFirst("@", "");
        }
    }

    // Non-ASCII test data is built from code points, so the source file stays plain ASCII
    private static String codePointString(int... codePoints) {
        return new String(codePoints, 0, codePoints.length);
    }

    private static String randomInteresting(Random rnd) {
        return INTERESTING[rnd.nextInt(INTERESTING.length)];
    }

    /** A line of random characters, often with a command word and sometimes with a source prefix. */
    static String randomLine(Random rnd) {
        int length = rnd.nextInt(121);
        StringBuilder body = new StringBuilder(length);
        for (int i = 0; i < length; i++)
            body.append(RANDOM_ALPHABET.charAt(rnd.nextInt(RANDOM_ALPHABET.length())));
        String line = body.toString();
        if (rnd.nextBoolean())
            line = COMMANDS[rnd.nextInt(COMMANDS.length)] + " " + line;
        if (rnd.nextInt(10) < 3)
            line = ":" + RANDOM_PREFIXES[rnd.nextInt(RANDOM_PREFIXES.length)] + " " + line;
        return line;
    }

    /** The line as a Java string literal that can be pasted into a test. */
    static String toJavaLiteral(String s) {
        StringBuilder out = new StringBuilder(s.length() + 2);
        out.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\\':
                    out.append("\\\\");
                    break;
                case '"':
                    out.append("\\\"");
                    break;
                case '\r':
                    out.append("\\r");
                    break;
                case '\n':
                    out.append("\\n");
                    break;
                case '\t':
                    out.append("\\t");
                    break;
                default:
                    if (c >= 0x20 && c <= 0x7E)
                        out.append(c);
                    else
                        out.append(String.format("\\u%04X", (int) c));
            }
        }
        out.append('"');
        return out.toString();
    }

}
