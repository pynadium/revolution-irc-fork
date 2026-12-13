package io.mrarm.irc.protocol.irc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.fail;

import android.app.Application;

import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLog;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Throws malformed and mutated IRC lines at {@link MessageHandler}.
 * <p>
 * The socket read loop catches {@link InvalidMessageException} and {@link RuntimeException}, so
 * the contract tested here is stricter: {@code handleLine} may let out only an
 * InvalidMessageException (or nothing). Any other throwable is a defect. Defects that are already
 * known and described by an ignored test in {@link ParserHandlersTest} are counted, not failed.
 * <p>
 * Every fuzzed line runs on a fresh session built by {@link ParserHarness#create}, so the line
 * plus the preamble of its profile reproduce a failure on their own. The random generators are
 * seeded from {@link IrcLineFuzzer#rngSeed}, so a run is repeatable.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, application = Application.class)
public class MessageHandlerFuzzTest {

    private static final int MAX_SIGNATURES = 20;
    private static final int STACK_FRAMES_SHOWN = 8;
    // Robolectric keeps every Log call in memory; thousands of fresh sessions would pile them up
    private static final int LOG_CLEAR_INTERVAL = 200;
    // A family fuzz whose lines mostly end as INVALID is not reaching the handlers any more: the
    // wiring or the preamble changed. Garbage lines are random, so they have no such floor.
    private static final double MIN_OK_SHARE = 0.10;

    private static final List<IrcLineFuzzer.Seed> ALL_SEEDS = IrcLineFuzzer.allSeeds();
    private static final List<String> DONOR_LINES = donorLines();
    private static final List<String> TARGETED_DONOR_LINES = targetedDonorLines();

    // Held strongly: a logger nobody references can be collected and lose its level
    private static Logger serverTimeLogger;
    private static Level serverTimeLoggerLevel;

    private final Map<String, Failure> failures = new LinkedHashMap<>();
    private final Map<ParserHarness.KnownDefect, Integer> knownDefectCounts =
            new EnumMap<>(ParserHarness.KnownDefect.class);
    private final Set<String> droppedSignatures = new HashSet<>();
    private int linesRun;
    // Outcomes of the lines fed by runLine, for the summary and the minimum OK share
    private int okLines;
    private int invalidLines;
    private int knownDefectLines;

    // ServerTimeCapability logs a warning for every unparsable time tag, which the mutations
    // produce by the thousand
    @BeforeClass
    public static void quietServerTimeLogger() {
        serverTimeLogger = Logger.getLogger("ServerTimeCapability");
        serverTimeLoggerLevel = serverTimeLogger.getLevel();
        serverTimeLogger.setLevel(Level.SEVERE);
    }

    @AfterClass
    public static void restoreServerTimeLogger() {
        if (serverTimeLogger != null)
            serverTimeLogger.setLevel(serverTimeLoggerLevel);
    }

    private static List<String> donorLines() {
        List<String> lines = new ArrayList<>();
        for (IrcLineFuzzer.Seed seed : ALL_SEEDS)
            lines.add(seed.line());
        return lines;
    }

    // Splice donors for the targeted scripts: every seed plus every line of every script
    private static List<String> targetedDonorLines() {
        List<String> lines = new ArrayList<>(donorLines());
        for (List<String> script : IrcLineFuzzer.TARGETED_SCRIPTS)
            lines.addAll(script);
        return lines;
    }

    @Test
    public void seedsBehaveAsToday() {
        List<String> mismatches = new ArrayList<>();
        for (IrcLineFuzzer.Family family : IrcLineFuzzer.Family.values()) {
            List<IrcLineFuzzer.Seed> seeds = family.seeds();
            for (int s = 0; s < seeds.size(); s++) {
                IrcLineFuzzer.Seed seed = seeds.get(s);
                for (ParserHarness.Profile profile : ParserHarness.Profile.values()) {
                    Throwable thrown = ParserHarness.create(profile).feedCatching(seed.line());
                    ParserHarness.Outcome actual = ParserHarness.classify(thrown);
                    ParserHarness.Outcome expected = expectedOutcome(seed.expect(), profile);
                    if (actual != expected) {
                        mismatches.add(family + "#" + s + " " + profile + ": expected " + expected + " but was "
                                + actual + (thrown != null ? " (" + thrown + ")" : "") + "\n    line="
                                + IrcLineFuzzer.toJavaLiteral(seed.line()));
                    }
                    afterLine();
                }
            }
        }
        if (!mismatches.isEmpty()) {
            fail(mismatches.size() + " seed(s) do not behave as expected:\n  " + String.join("\n  ", mismatches));
        }
    }

    private static ParserHarness.Outcome expectedOutcome(IrcLineFuzzer.Expect expect, ParserHarness.Profile profile) {
        switch (expect) {
            case OK:
                return ParserHarness.Outcome.OK;
            case INVALID:
                return ParserHarness.Outcome.INVALID;
            default:
                return profile == ParserHarness.Profile.CAPS ? ParserHarness.Outcome.OK
                        : ParserHarness.Outcome.INVALID;
        }
    }

    @Test
    public void fuzzTokenizer() {
        fuzzFamily("fuzzTokenizer", IrcLineFuzzer.Family.TOKENIZER);
    }

    @Test
    public void fuzzRegistration() {
        fuzzFamily("fuzzRegistration", IrcLineFuzzer.Family.REGISTRATION);
    }

    @Test
    public void fuzzMembership() {
        fuzzFamily("fuzzMembership", IrcLineFuzzer.Family.MEMBERSHIP);
    }

    @Test
    public void fuzzMode() {
        fuzzFamily("fuzzMode", IrcLineFuzzer.Family.MODE);
    }

    @Test
    public void fuzzTopic() {
        fuzzFamily("fuzzTopic", IrcLineFuzzer.Family.TOPIC);
    }

    @Test
    public void fuzzMessages() {
        fuzzFamily("fuzzMessages", IrcLineFuzzer.Family.MESSAGES);
    }

    @Test
    public void fuzzWhoisAndList() {
        fuzzFamily("fuzzWhoisAndList", IrcLineFuzzer.Family.WHOIS_LIST);
    }

    @Test
    public void fuzzCapAndMisc() {
        fuzzFamily("fuzzCapAndMisc", IrcLineFuzzer.Family.CAP_MISC);
    }

    // Every prefix of every seed, then random mutations of it, on both profiles
    private void fuzzFamily(String testName, IrcLineFuzzer.Family family) {
        List<IrcLineFuzzer.Seed> seeds = family.seeds();
        for (ParserHarness.Profile profile : ParserHarness.Profile.values()) {
            for (int s = 0; s < seeds.size(); s++) {
                String base = seeds.get(s).line();
                for (int cut = 0; cut < base.length(); cut++) {
                    runLine(profile, family.name(), s, "truncate at " + cut, null, base.substring(0, cut));
                }
                for (int k = 0; k < IrcLineFuzzer.RANDOM_MUTATIONS_PER_SEED; k++) {
                    long rngSeed = IrcLineFuzzer.rngSeed(family, s * IrcLineFuzzer.RANDOM_MUTATIONS_PER_SEED + k,
                            profile);
                    IrcLineFuzzer.Mutation mutation = IrcLineFuzzer.mutate(base, new Random(rngSeed), DONOR_LINES);
                    runLine(profile, family.name(), s, mutation.description(), rngSeed, mutation.line());
                }
            }
        }
        printOutcomeSummary(testName);
        finish(testName);
        assertMinimumOkShare(testName);
    }

    @Test
    public void fuzzGarbageLines() {
        for (ParserHarness.Profile profile : ParserHarness.Profile.values()) {
            for (int i = 0; i < IrcLineFuzzer.GARBAGE_LINES; i++) {
                long rngSeed = IrcLineFuzzer.rngSeedForTag(IrcLineFuzzer.GARBAGE_TAG, i, profile);
                runLine(profile, "GARBAGE", i, "randomLine", rngSeed, IrcLineFuzzer.randomLine(new Random(rngSeed)));
            }
        }
        printOutcomeSummary("fuzzGarbageLines");
        finish("fuzzGarbageLines");
    }

    // Several lines in a row on one session, so a line meets the state left by the ones before it
    @Test
    public void fuzzRandomSequences() {
        for (int i = 0; i < IrcLineFuzzer.SEQUENCES; i++) {
            ParserHarness.Profile profile = (i % 2 == 0) ? ParserHarness.Profile.CAPS : ParserHarness.Profile.BASIC;
            long rngSeed = IrcLineFuzzer.rngSeedForTag(IrcLineFuzzer.SEQUENCE_TAG, i, profile);
            Random rnd = new Random(rngSeed);
            ParserHarness harness = ParserHarness.create(profile);
            List<String> history = new ArrayList<>();
            for (int j = 0; j < IrcLineFuzzer.LINES_PER_SEQUENCE; j++) {
                String line = nextSequenceLine(rnd);
                history.add(line);
                Throwable thrown = harness.feedCatching(line);
                ParserHarness.Outcome outcome = ParserHarness.classify(thrown);
                afterLine();
                if (outcome == ParserHarness.Outcome.KNOWN_DEFECT) {
                    countKnownDefect(thrown);
                    // A known defect leaves the session half updated, so the lines after it mean nothing
                    break;
                } else if (outcome == ParserHarness.Outcome.UNEXPECTED) {
                    // The session state after an unexpected throwable is not trustworthy: stop this sequence
                    report(new Failure(profile, "SEQUENCE", i, "line " + (j + 1) + " of the sequence", rngSeed, line,
                            new ArrayList<>(history), thrown));
                    break;
                }
            }
        }
        finish("fuzzRandomSequences");
    }

    private static String nextSequenceLine(Random rnd) {
        int kind = rnd.nextInt(10);
        String seedLine = ALL_SEEDS.get(rnd.nextInt(ALL_SEEDS.size())).line();
        if (kind < 4)
            return seedLine;
        if (kind < 8)
            return IrcLineFuzzer.mutate(seedLine, rnd, DONOR_LINES).line();
        return IrcLineFuzzer.randomLine(rnd);
    }

    // Each known defect is replayed with the lines of its ignored test in ParserHandlersTest. The
    // matchers must still recognise it, otherwise the fuzz would report it as a new failure (or,
    // worse, a matcher that never matches would hide that the defect is gone).
    // When a defect is fixed this test fails: remove its constant from ParserHarness.KnownDefect and
    // enable the ignored test that describes it.
    @Test
    public void knownDefectMatchersRecogniseTheirDefects() throws Exception {
        // The NAMES line throws, so the end-of-names line of the ignored test is never reached
        assertScenarioHitsKnownDefect(ParserHarness.create(ParserHarness.Profile.BASIC),
                ParserHarness.KnownDefect.NAMES_PREFIX_WITHOUT_MODE,
                ":irc.test 005 me PREFIX=(o)@+ :are supported",
                ":irc.test 353 me = #chan :+bob");
        assertScenarioHitsKnownDefect(ParserHarness.bare(),
                ParserHarness.KnownDefect.CAP_DEL_ALIASES_REMOVED_TWICE,
                ":irc.test CAP * ACK :server-time batch",
                ":irc.test CAP me DEL :batch znc.in/batch");
        assertScenarioHitsKnownDefect(ParserHarness.bare(),
                ParserHarness.KnownDefect.CAP_REENABLE_HANDLER_COLLISION,
                ":irc.test CAP * ACK :batch",
                ":irc.test CAP me DEL :batch",
                ":irc.test CAP * ACK :batch");
    }

    // Every line but the last must pass; the last one must throw exactly the expected known defect
    private static void assertScenarioHitsKnownDefect(ParserHarness harness, ParserHarness.KnownDefect expected,
                                                      String... lines) throws InvalidMessageException {
        for (int i = 0; i < lines.length - 1; i++)
            harness.feed(lines[i]);
        Throwable thrown = harness.feedCatching(lines[lines.length - 1]);

        assertNotNull(expected + ": the last line did not throw, is the defect fixed?", thrown);
        assertEquals(expected + ": thrown " + thrown, ParserHarness.Outcome.KNOWN_DEFECT,
                ParserHarness.classify(thrown));
        assertEquals("thrown " + thrown, expected, ParserHarness.KnownDefect.match(thrown));
    }

    // Scripted sequences with one line mutated at a time: the defects behind them need state built by
    // the lines before, which neither the single-line nor the random-sequence fuzz builds on purpose
    @Test
    public void fuzzTargetedScripts() {
        List<List<String>> scripts = IrcLineFuzzer.TARGETED_SCRIPTS;
        for (int s = 0; s < scripts.size(); s++) {
            List<String> script = scripts.get(s);

            // The script as written: on a bare session and on both profiles
            runScript(ParserHarness.bare(), null, s, "unmutated script on a bare session", null, script);
            for (ParserHarness.Profile profile : ParserHarness.Profile.values()) {
                runScript(ParserHarness.create(profile), profile, s, "unmutated script", null, script);
            }

            for (ParserHarness.Profile profile : ParserHarness.Profile.values()) {
                for (int p = 0; p < script.size(); p++) {
                    for (int k = 0; k < IrcLineFuzzer.TARGETED_MUTATIONS_PER_LINE; k++) {
                        long rngSeed = IrcLineFuzzer.rngSeedForTag(IrcLineFuzzer.TARGETED_TAG + s, p * 1000 + k,
                                profile);
                        IrcLineFuzzer.Mutation mutation = IrcLineFuzzer.mutate(script.get(p), new Random(rngSeed),
                                TARGETED_DONOR_LINES);
                        List<String> variant = new ArrayList<>(script);
                        variant.set(p, mutation.line());
                        runScript(ParserHarness.create(profile), profile, s,
                                "line " + (p + 1) + " of the script mutated by " + mutation.description(), rngSeed,
                                variant);
                    }
                }
            }
        }
        finish("fuzzTargetedScripts");

        int knownDefectHits = 0;
        for (int count : knownDefectCounts.values())
            knownDefectHits += count;
        if (knownDefectHits == 0) {
            fail("fuzzTargetedScripts: the targeted scripts no longer reach the known defects; check the matchers"
                    + " in ParserHarness.KnownDefect or the scripts in IrcLineFuzzer.TARGETED_SCRIPTS");
        }
    }

    // Feeds the lines in order and stops at the first one that throws, whatever it throws: the
    // session is not meaningful after that. The profile is null for a bare session.
    private void runScript(ParserHarness harness, ParserHarness.Profile profile, int scriptIndex, String description,
                           Long rngSeed, List<String> lines) {
        for (int q = 0; q < lines.size(); q++) {
            String line = lines.get(q);
            Throwable thrown = harness.feedCatching(line);
            if (thrown == null)
                continue;
            ParserHarness.Outcome outcome = ParserHarness.classify(thrown);
            if (outcome == ParserHarness.Outcome.KNOWN_DEFECT) {
                countKnownDefect(thrown);
            } else if (outcome == ParserHarness.Outcome.UNEXPECTED) {
                report(new Failure(profile, "TARGETED", scriptIndex, description + ", failed at line " + (q + 1),
                        rngSeed, line, new ArrayList<>(lines), thrown));
            }
            break;
        }
        afterLine();
    }

    private void runLine(ParserHarness.Profile profile, String family, int seedIndex, String mutation, Long rngSeed,
                         String line) {
        Throwable thrown = ParserHarness.create(profile).feedCatching(line);
        ParserHarness.Outcome outcome = ParserHarness.classify(thrown);
        if (outcome == ParserHarness.Outcome.OK) {
            okLines++;
        } else if (outcome == ParserHarness.Outcome.INVALID) {
            invalidLines++;
        } else if (outcome == ParserHarness.Outcome.KNOWN_DEFECT) {
            knownDefectLines++;
            countKnownDefect(thrown);
        } else {
            report(new Failure(profile, family, seedIndex, mutation, rngSeed, line, null, thrown));
        }
        afterLine();
    }

    // Lines that end as UNEXPECTED are not in the summary: they fail the test anyway
    private void printOutcomeSummary(String testName) {
        int total = okLines + invalidLines + knownDefectLines;
        System.out.println(testName + ": OK " + okLines + "/" + total + " (" + percent(okShare()) + "%), INVALID "
                + invalidLines + ", KNOWN " + knownDefectLines);
    }

    private double okShare() {
        int total = okLines + invalidLines + knownDefectLines;
        return total == 0 ? 0.0 : (double) okLines / total;
    }

    private static String percent(double share) {
        return String.format(Locale.ROOT, "%.1f", share * 100.0);
    }

    private void assertMinimumOkShare(String testName) {
        double share = okShare();
        if (share < MIN_OK_SHARE) {
            fail(testName + ": only " + percent(share) + "% of the lines were handled without error, the minimum is "
                    + percent(MIN_OK_SHARE) + "%. A lower share means the fuzz no longer reaches the handlers"
                    + " (the harness wiring or the preamble changed), so a clean run proves little.");
        }
    }

    private void afterLine() {
        if (++linesRun % LOG_CLEAR_INTERVAL == 0)
            ShadowLog.clear();
    }

    private void countKnownDefect(Throwable thrown) {
        knownDefectCounts.merge(ParserHarness.KnownDefect.match(thrown), 1, Integer::sum);
    }

    // One entry per distinct failure; the shortest reproducer is kept
    private void report(Failure failure) {
        String signature = signatureOf(failure.error);
        Failure existing = failures.get(signature);
        if (existing == null) {
            if (failures.size() >= MAX_SIGNATURES) {
                droppedSignatures.add(signature);
                return;
            }
            failures.put(signature, failure);
        } else if (failure.size() < existing.size()) {
            failures.put(signature, failure);
        }
    }

    // Exception class plus the first frame of the app code that threw it
    private static String signatureOf(Throwable t) {
        String where = "no app frame";
        for (StackTraceElement frame : t.getStackTrace()) {
            if (frame.getClassName().startsWith("io.mrarm.irc.")) {
                where = simpleName(frame.getClassName()) + "." + frame.getMethodName() + ":" + frame.getLineNumber();
                break;
            }
        }
        return t.getClass().getName() + " at " + where;
    }

    private static String simpleName(String className) {
        return className.substring(className.lastIndexOf('.') + 1);
    }

    private void finish(String testName) {
        for (Map.Entry<ParserHarness.KnownDefect, Integer> entry : knownDefectCounts.entrySet())
            System.out.println(testName + ": known defect " + entry.getKey() + " hit " + entry.getValue() + " time(s)");
        if (failures.isEmpty())
            return;
        StringBuilder message = new StringBuilder();
        message.append(testName).append(": ").append(failures.size()).append(" distinct unexpected failure(s)");
        if (!droppedSignatures.isEmpty())
            message.append(" (").append(droppedSignatures.size()).append(" more distinct signatures not listed)");
        message.append(", shortest reproducer of each:\n");
        int n = 1;
        for (Map.Entry<String, Failure> entry : failures.entrySet()) {
            Failure f = entry.getValue();
            message.append('\n').append('[').append(n++).append("] ").append(entry.getKey()).append('\n');
            message.append("    profile=").append(f.profile).append(" family=").append(f.family)
                    .append(" seedIndex=").append(f.seedIndex).append(" mutation=").append(f.mutation)
                    .append(" rngSeed=").append(f.rngSeed != null ? f.rngSeed.toString() : "n/a").append('\n');
            if (f.sequence != null) {
                message.append("    lines of the sequence, in order:\n");
                for (String line : f.sequence)
                    message.append("      ").append(IrcLineFuzzer.toJavaLiteral(line)).append('\n');
            } else {
                message.append("    line=").append(IrcLineFuzzer.toJavaLiteral(f.line)).append('\n');
            }
            message.append("    error=").append(f.error).append('\n');
            StackTraceElement[] frames = f.error.getStackTrace();
            for (int i = 0; i < frames.length && i < STACK_FRAMES_SHOWN; i++)
                message.append("      at ").append(frames[i]).append('\n');
        }
        fail(message.toString());
    }

    private static final class Failure {

        final ParserHarness.Profile profile;
        final String family;
        final int seedIndex;
        final String mutation;
        final Long rngSeed;
        final String line;
        // Null for a single line; for a random sequence, every line fed up to and including the failing
        // one; for a targeted script, the whole script variant (the failing line is in "line")
        final List<String> sequence;
        final Throwable error;

        Failure(ParserHarness.Profile profile, String family, int seedIndex, String mutation, Long rngSeed,
                String line, List<String> sequence, Throwable error) {
            this.profile = profile;
            this.family = family;
            this.seedIndex = seedIndex;
            this.mutation = mutation;
            this.rngSeed = rngSeed;
            this.line = line;
            this.sequence = sequence;
            this.error = error;
        }

        int size() {
            if (sequence == null)
                return line.length();
            int total = 0;
            for (String l : sequence)
                total += l.length();
            return total;
        }

    }

}
