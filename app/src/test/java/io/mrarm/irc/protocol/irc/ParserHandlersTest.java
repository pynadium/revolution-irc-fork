package io.mrarm.irc.protocol.irc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;

import org.junit.Ignore;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.List;

import io.mrarm.irc.protocol.irc.cap.BatchCapability;
import io.mrarm.irc.protocol.irc.cap.Capability;
import io.mrarm.irc.protocol.irc.cap.ServerTimeCapability;

/**
 * Current behaviour of the line parser and of the handlers that keep the channel and server
 * state (ISUPPORT, NAMES, MODE, tokenizer edge cases).
 * <p>
 * Tests marked {@code @Ignore} describe the intended behaviour of known defects: they fail today
 * and are enabled once the defect is fixed. {@link MessageHandlerFuzzTest} knows the same
 * defects through {@link ParserHarness.KnownDefect}.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, application = Application.class)
public class ParserHandlersTest {

    private static void assertInvalid(ParserHarness harness, String line) {
        Throwable thrown = harness.feedCatching(line);
        assertTrue("expected InvalidMessageException for " + IrcLineFuzzer.toJavaLiteral(line) + " but got " + thrown,
                thrown instanceof InvalidMessageException);
    }

    private static ChannelData.Member member(ParserHarness harness, String channel, String nick) {
        ChannelData.Member member = harness.channel(channel).getMember(harness.uuid(nick));
        assertNotNull("no member " + nick + " in " + channel, member);
        return member;
    }

    private static void assertMember(ParserHarness harness, String channel, String nick, String expectedModes,
                                     String expectedPrefixes) {
        ChannelData.Member member = member(harness, channel, nick);
        if (expectedModes == null)
            assertNull("modes of " + nick, member.getModeList());
        else
            assertEquals("modes of " + nick, expectedModes, String.valueOf(member.getModeList()));
        if (expectedPrefixes == null)
            assertNull("prefixes of " + nick, member.getNickPrefixes());
        else
            assertEquals("prefixes of " + nick, expectedPrefixes, String.valueOf(member.getNickPrefixes()));
    }

    // ISUPPORT

    @Test
    public void isupportPrefixChantypesChanmodesAreApplied() throws Exception {
        ParserHarness harness = ParserHarness.bare();
        harness.feed(":irc.test 005 me CHANTYPES=#& PREFIX=(qaohv)~&@%+ CHANMODES=beI,k,l,imnpst NETWORK=Test"
                + " :are supported by this server");

        ServerSupportList support = harness.data().getSupportList();
        assertEquals("qaohv", support.getSupportedNickPrefixModes().toString());
        assertEquals("~&@%+", support.getSupportedNickPrefixes().toString());
        assertEquals("#&", support.getSupportedChannelTypes().toString());
        assertEquals("beI", support.getSupportedListChannelModes().toString());
        assertEquals("k", support.getSupportedValueExactUnsetChannelModes().toString());
        assertEquals("l", support.getSupportedValueChannelModes().toString());
        assertEquals("imnpst", support.getSupportedFlagChannelModes().toString());
    }

    @Test
    public void isupportParametersWithoutValueAreIgnored() throws Exception {
        ParserHarness harness = ParserHarness.bare();
        harness.feed(":irc.test 005 me PREFIX -PREFIX CHANTYPES CHANMODES :are supported");

        assertDefaultSupport(harness.data().getSupportList());
    }

    @Test
    public void isupportChanmodesWithFewerThanFourGroupsKeepsPrevious() throws Exception {
        ParserHarness harness = ParserHarness.bare();
        harness.feed(":irc.test 005 me CHANMODES=beI,k,l,imnpst :are supported");
        harness.feed(":irc.test 005 me CHANMODES=a,b,c :are supported");

        // The malformed list is ignored, so the values from the valid one stay (the list modes differ
        // from the default "b", so a reset to the defaults would show)
        ServerSupportList support = harness.data().getSupportList();
        assertEquals("beI", support.getSupportedListChannelModes().toString());
        assertEquals("k", support.getSupportedValueExactUnsetChannelModes().toString());
        assertEquals("l", support.getSupportedValueChannelModes().toString());
        assertEquals("imnpst", support.getSupportedFlagChannelModes().toString());
    }

    @Test
    public void isupportPrefixWithoutParenthesesKeepsModes() throws Exception {
        ParserHarness harness = ParserHarness.bare();
        harness.feed(":irc.test 005 me PREFIX=~@+ :are supported");

        ServerSupportList support = harness.data().getSupportList();
        assertEquals("ov", support.getSupportedNickPrefixModes().toString());
        assertEquals("~@+", support.getSupportedNickPrefixes().toString());
    }

    // The last parameter is the human readable text ("are supported ..."), so it is never parsed
    @Test
    public void isupportLastParameterIsNotParsed() throws Exception {
        ParserHarness harness = ParserHarness.bare();
        harness.feed(":irc.test 005 me CHANTYPES=!");

        assertEquals("#", harness.data().getSupportList().getSupportedChannelTypes().toString());
    }

    private static void assertDefaultSupport(ServerSupportList support) {
        assertEquals("ov", support.getSupportedNickPrefixModes().toString());
        assertEquals("@+", support.getSupportedNickPrefixes().toString());
        assertEquals("#", support.getSupportedChannelTypes().toString());
        assertEquals("b", support.getSupportedListChannelModes().toString());
        assertEquals("k", support.getSupportedValueExactUnsetChannelModes().toString());
        assertEquals("l", support.getSupportedValueChannelModes().toString());
        assertEquals("imnpst", support.getSupportedFlagChannelModes().toString());
    }

    // NAMES

    @Test
    public void namesSetMembersWithPrefixModes() {
        ParserHarness harness = ParserHarness.create(ParserHarness.Profile.BASIC);

        assertEquals(5, harness.channel("#chan").getMembers().size());
        assertMember(harness, "#chan", "me", "q", "~");
        assertMember(harness, "#chan", "op", "o", "@");
        assertMember(harness, "#chan", "half", "h", "%");
        assertMember(harness, "#chan", "voice", "v", "+");
        assertMember(harness, "#chan", "plain", null, null);
    }

    @Test
    public void namesWithMultiPrefixKeepsAllPrefixes() throws Exception {
        ParserHarness harness = ParserHarness.create(ParserHarness.Profile.CAPS);
        harness.feed(":irc.test 353 me = #chan :@+multi");
        harness.feed(":irc.test 366 me #chan :End of /NAMES list.");

        assertMember(harness, "#chan", "multi", "ov", "@+");
    }

    // Without multi-prefix only the first character is a prefix, the rest stays in the nick
    @Test
    public void namesWithoutMultiPrefixKeepsFirstPrefix() throws Exception {
        ParserHarness harness = ParserHarness.create(ParserHarness.Profile.BASIC);
        harness.feed(":irc.test 353 me = #chan :@+multi");
        harness.feed(":irc.test 366 me #chan :End of /NAMES list.");

        assertMember(harness, "#chan", "+multi", "o", "@");
    }

    @Test
    public void namesDoubleSpaceDoesNotThrow() throws Exception {
        ParserHarness harness = ParserHarness.create(ParserHarness.Profile.BASIC);
        harness.feed(":irc.test 353 me = #chan :a  b");
        harness.feed(":irc.test 366 me #chan :End of /NAMES list.");

        assertMember(harness, "#chan", "a", null, null);
        assertMember(harness, "#chan", "b", null, null);
    }

    @Test
    public void endOfNamesForUnjoinedChannelIsInvalid() {
        ParserHarness harness = ParserHarness.create(ParserHarness.Profile.BASIC);

        assertInvalid(harness, ":irc.test 366 me #nowhere :End of /NAMES list.");
    }

    // MODE

    @Test
    public void modeAppliesPrefixListAndFlagModes() throws Exception {
        ParserHarness harness = ParserHarness.create(ParserHarness.Profile.BASIC);
        harness.feed(":op!o@h MODE #chan +o-v+b+l+m plain voice *!*@bad 50");

        // +o on a member without modes adds the mode and its prefix
        assertMember(harness, "#chan", "plain", "o", "@");
        // -v on a member whose only mode was v clears both
        assertMember(harness, "#chan", "voice", null, null);

        ChannelData channel = harness.channel("#chan");
        assertTrue(channel.getFlagMode('m'));
        assertTrue(channel.getListModes().get('b').contains("*!*@bad"));
        // The value of +l (50) has no getter on ChannelData, so it is not asserted
    }

    @Test
    public void modeMissingParameterIsInvalid() {
        ParserHarness harness = ParserHarness.create(ParserHarness.Profile.BASIC);

        assertInvalid(harness, ":op!o@h MODE #chan +o");
    }

    @Test
    public void modeUnknownCharacterIsInvalid() {
        ParserHarness harness = ParserHarness.create(ParserHarness.Profile.BASIC);

        assertInvalid(harness, ":op!o@h MODE #chan +Z");
    }

    @Test
    public void modeOnUnjoinedChannelIsInvalid() {
        ParserHarness harness = ParserHarness.create(ParserHarness.Profile.BASIC);

        assertInvalid(harness, ":op!o@h MODE #nowhere +m");
    }

    // The double space makes the first parameter (the target) empty
    @Test
    public void modeEmptyTargetIsInvalid() {
        ParserHarness harness = ParserHarness.create(ParserHarness.Profile.BASIC);

        assertInvalid(harness, ":op!o@h MODE  +m");
    }

    // y is advertised as a prefix mode but the server lists one prefix character fewer than modes
    @Test
    public void modePrefixModeWithoutPrefixCharIsInvalid() throws Exception {
        ParserHarness harness = ParserHarness.create(ParserHarness.Profile.BASIC);
        harness.feed(":irc.test 005 me PREFIX=(qaohvy)~&@%+ :are supported");

        assertInvalid(harness, ":op!o@h MODE #chan +y plain");
    }

    // Tokenizer

    @Test
    public void emptyLineIsIgnored() throws Exception {
        ParserHarness harness = ParserHarness.bare();
        harness.feed("");

        assertTrue(harness.sent().isEmpty());
        assertTrue(harness.data().getJoinedChannelList().isEmpty());
    }

    @Test
    public void tagsWithoutCommandAreInvalid() {
        assertInvalid(ParserHarness.bare(), "@a=b");
    }

    @Test
    public void prefixWithoutCommandIsInvalid() {
        assertInvalid(ParserHarness.bare(), ":irc.test");
    }

    // Known defects: intended behaviour, fails until the defect is fixed

    // A NAMES entry with a prefix character that has no matching mode in PREFIX throws instead
    // of keeping the member
    @Ignore("P24: NAMES entry with a prefix that has no matching PREFIX mode throws IndexOutOfBoundsException")
    @Test
    public void namesPrefixWithoutMatchingModeKeepsMember() throws Exception {
        ParserHarness harness = ParserHarness.create(ParserHarness.Profile.BASIC);
        harness.feed(":irc.test 005 me PREFIX=(o)@+ :are supported");
        harness.feed(":irc.test 353 me = #chan :+bob");
        harness.feed(":irc.test 366 me #chan :End of /NAMES list.");

        ChannelData.Member bob = member(harness, "#chan", "bob");
        assertEquals("+", String.valueOf(bob.getNickPrefixes()));
        assertTrue("bob has no mode", bob.getModeList() == null || bob.getModeList().length() == 0);
    }

    // CAP DEL that names both aliases of one capability removes it twice: it throws or drops
    // an unrelated capability
    @Ignore("P25: CAP DEL naming both aliases of a capability removes it twice and throws IndexOutOfBoundsException")
    @Test
    public void capDelOfBothAliasesRemovesCapabilityOnce() throws Exception {
        ParserHarness harness = ParserHarness.bare();
        harness.feed(":irc.test CAP * ACK :server-time batch");
        harness.feed(":irc.test CAP me DEL :batch znc.in/batch");

        List<Capability> enabled = harness.data().getCapabilityManager().getEnabledCapabilities();
        assertEquals(1, enabled.size());
        assertTrue(enabled.get(0) instanceof ServerTimeCapability);
    }

    // CAP DEL leaves the handler of the capability registered, so enabling it again collides
    @Ignore("P7: CAP ACK after CAP DEL of the same capability throws a handler registration name collision")
    @Test
    public void capAckAfterDelEnablesCapabilityAgain() throws Exception {
        ParserHarness harness = ParserHarness.bare();
        harness.feed(":irc.test CAP * ACK :batch");
        harness.feed(":irc.test CAP me DEL :batch");
        harness.feed(":irc.test CAP * ACK :batch");

        boolean batchEnabled = false;
        for (Capability capability : harness.data().getCapabilityManager().getEnabledCapabilities()) {
            if (capability instanceof BatchCapability)
                batchEnabled = true;
        }
        assertTrue("batch is enabled again", batchEnabled);
    }

}
