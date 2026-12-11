/*
 * FPTN Android Client
 * Copyright (C) 2026  Skokov Stanislav, Enin Sergey
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 *
 * Website: https://fptn.org
 */

package org.fptn.vpn.network;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;

import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Locale;
import java.util.Set;

@RunWith(AndroidJUnit4.class)
public class DomainBlockerTest {

    private static final int PROTO_TCP = 6;
    private static final int PROTO_UDP = 17;
    private static final int IPV4_HEADER_LENGTH = 20;
    private static final int UDP_HEADER_LENGTH = 8;

    private static final byte[] CLIENT_IP = {10, 10, 0, 1};
    private static final byte[] SERVER_IP = {77, (byte) 88, 44, (byte) 242};
    private static final byte[] LOOPBACK_IPV6 =
            {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1};

    private Context context;
    private Locale previousLocale;

    @Before
    public void setUp() {
        context = ApplicationProvider.getApplicationContext();
        previousLocale = Locale.getDefault();
    }

    @After
    public void restoreLocale() {
        Locale.setDefault(previousLocale);
    }

    @Test
    public void matchesDomainAndParentsFromUserList() {
        DomainBlocker blocker = blocker("example.com\nblocked.org,domain:third.net", false);

        assertTrue(blocker.isDomainBlocked("example.com"));
        assertTrue(blocker.isDomainBlocked("sub.example.com"));
        assertTrue(blocker.isDomainBlocked("blocked.org"));
        assertTrue(blocker.isDomainBlocked("sub.third.net"));
        assertFalse(blocker.isDomainBlocked("other.com"));
        assertFalse(blocker.isDomainBlocked("com"));
    }

    @Test
    public void normalizesTrailingDotAndDomainPrefix() {
        DomainBlocker blocker = blocker(" EXAMPLE.COM. \n domain:blocked.org. ", false);

        assertTrue(blocker.isDomainBlocked("example.com"));
        assertTrue(blocker.isDomainBlocked("sub.example.com"));
        assertTrue(blocker.isDomainBlocked("blocked.org"));
        assertEquals("example.com", DomainBlocker.normalizeDomain(" EXAMPLE.COM. "));
        assertNull(DomainBlocker.normalizeDomain("."));
    }

    @Test
    public void advancedModeMatchesBareZones() {
        DomainBlocker blocker = blocker(".cn\n.рф.", true);

        assertTrue(blocker.isDomainBlocked("example.cn"));
        assertTrue(blocker.isDomainBlocked("sub.example.cn"));
        assertTrue(blocker.isDomainBlocked("example.xn--p1ai"));
        assertTrue(blocker.isDomainBlocked("cn"));
        assertFalse(blocker.isDomainBlocked("example.com"));
    }

    @Test
    public void advancedModeUsesNonTransitionalIdn() {
        DomainBlocker blocker = blocker("faß.de\nпример.рф", true);

        assertTrue(blocker.isDomainBlocked("xn--fa-hia.de"));
        assertTrue(blocker.isDomainBlocked("sub.xn--fa-hia.de"));
        assertTrue(blocker.isDomainBlocked("xn--e1afmkfd.xn--p1ai"));
        assertFalse(blocker.isDomainBlocked("fass.de"));
    }

    @Test
    public void advancedModeRejectsInvalidRules() {
        DomainBlocker blocker = blocker(
                "https://example.com\nbad_domain.com\nexample..com\nvalid.test", true);

        assertFalse(blocker.isDomainBlocked("example.com"));
        assertFalse(blocker.isDomainBlocked("bad_domain.com"));
        assertFalse(blocker.isDomainBlocked("example..com"));
        assertTrue(blocker.isDomainBlocked("valid.test"));
    }

    @Test
    public void bareZonesRemainDisabledOutsideAdvancedMode() {
        DomainBlocker blocker = blocker("com\nexample.com", false);

        assertTrue(blocker.isDomainBlocked("example.com"));
        assertFalse(blocker.isDomainBlocked("other.com"));
        assertFalse(blocker.isDomainBlocked("com"));
    }

    @Test
    public void matchingUsesRootLocale() {
        Locale.setDefault(Locale.forLanguageTag("tr-TR"));
        DomainBlocker blocker = blocker("I.COM", false);

        assertTrue(blocker.isDomainBlocked("i.com"));
        assertTrue(blocker.isDomainBlocked("WWW.I.COM"));
        assertEquals("i.com", dnsQuery("I.COM", 1).getDnsDomain());
        assertEquals("i.com", tlsPacket("I.COM").getSni());
    }

    @Test
    public void userBlacklistOverridesBuiltInAllowlist() {
        DomainBlocker blocker = blocker("crashlytics.com", false);

        assertTrue(blocker.isDomainBlocked("crashlytics.com"));
        assertTrue(blocker.isDomainBlocked("sub.crashlytics.com"));
    }

    @Test
    public void moreSpecificAllowRuleWinsOverUserParentRule() {
        DomainBlocker blocker = blocker("googleapis.com", false);

        assertFalse(blocker.isDomainBlocked("crashlyticsreports-pa.googleapis.com"));
        assertTrue(blocker.isDomainBlocked("other.googleapis.com"));
    }

    @Test
    public void matchesNormalizesDomainForSplitTunneling() {
        String rule = DomainBlocker.normalizeDomain("EXAMPLE.COM.");
        Set<String> rules = Collections.singleton(rule);

        assertTrue(DomainBlocker.matches(rules, "WWW.EXAMPLE.COM."));
        assertTrue(DomainBlocker.matches(rules, "example.com"));
        assertFalse(DomainBlocker.matches(rules, "other.com"));
        assertFalse(DomainBlocker.matches(rules, null));
    }

    @Test
    public void matchesIgnoresBareTldRulesForSplitTunneling() {
        Set<String> rules = Collections.singleton("com");

        assertFalse(DomainBlocker.matches(rules, "example.com"));
        assertFalse(DomainBlocker.matches(rules, "sub.example.com"));
        assertFalse(DomainBlocker.matches(rules, "com"));
    }

    @Test
    public void processPacketReturnsLoopbackAnswers() {
        DomainBlocker blocker = blocker("example.com", false);

        byte[] aRaw = blocker.processPacket(dnsQuery("example.com", 1));
        assertNotNull(aRaw);
        IPPacket aAnswer = packet(aRaw);
        assertTrue(aAnswer.isDnsResponse());
        assertEquals("127.0.0.1", aAnswer.getDnsAddresses().get(0).getHostAddress());

        byte[] aaaaRaw = blocker.processPacket(dnsQuery("sub.example.com", 28));
        assertNotNull(aaaaRaw);
        IPPacket aaaaAnswer = packet(aaaaRaw);
        assertTrue(aaaaAnswer.isDnsResponse());
        assertArrayEquals(LOOPBACK_IPV6, aaaaAnswer.getDnsAddresses().get(0).getAddress());
    }

    @Test
    public void processPacketReturnsNxdomainForOtherQueryTypes() {
        DomainBlocker blocker = blocker("example.com", false);

        byte[] raw = blocker.processPacket(dnsQuery("example.com", 65));

        assertNotNull(raw);
        assertTrue(packet(raw).isDnsResponse());
        assertEquals(3, raw[IPV4_HEADER_LENGTH + UDP_HEADER_LENGTH + 3] & 0x0F);
    }

    @Test
    public void processPacketIgnoresUnblockedDomains() {
        DomainBlocker blocker = blocker("example.com", false);

        assertNull(blocker.processPacket(dnsQuery("other.com", 1)));
    }

    @Test
    public void blockBySniReturnsTcpResetOnlyForBlockedDomains() {
        DomainBlocker blocker = blocker("example.com", false);
        IPPacket query = tlsPacket("www.example.com");

        byte[] raw = blocker.blockBySni(query);

        assertNotNull(raw);
        IPPacket reply = packet(raw);
        assertTrue(reply.isTcp());
        assertEquals(IPPacket.FLAG_RST | IPPacket.FLAG_ACK, raw[IPV4_HEADER_LENGTH + 13] & 0xFF);
        assertEquals(query.getSourcePort(), reply.getDestinationPort());
        assertEquals(query.getDestinationPort(), reply.getSourcePort());
        assertEquals(query.getAcknowledgment(), reply.getSequence());
        assertEquals(query.getSequence() + query.getPayloadLength(), reply.getAcknowledgment());
        assertNull(blocker.blockBySni(tlsPacket("other.com")));
    }

    @Test
    public void loadsBundledLists() {
        DomainBlocker adBlocker = new DomainBlocker(context, true, null, false, false);
        DomainBlocker detectorBlocker = new DomainBlocker(context, false, null, true, false);

        assertTrue(adBlocker.isDomainBlocked("doubleclick.net"));
        assertTrue(detectorBlocker.isDomainBlocked("www.1c.ru"));
    }

    private DomainBlocker blocker(String rules, boolean advancedModeEnabled) {
        return new DomainBlocker(context, false, rules, false, advancedModeEnabled);
    }

    private static IPPacket dnsQuery(String domain, int type) {
        ByteArrayOutputStream dns = new ByteArrayOutputStream();
        writeU16(dns, 0x1234);
        writeU16(dns, 0x0100);
        writeU16(dns, 1);
        writeU16(dns, 0);
        writeU16(dns, 0);
        writeU16(dns, 0);
        writeName(dns, domain);
        writeU16(dns, type);
        writeU16(dns, 1);
        return packet(ipv4(PROTO_UDP, udp(51234, 53, dns.toByteArray())));
    }

    private static IPPacket tlsPacket(String serverName) {
        return packet(ipv4(PROTO_TCP, tcp(51234, 443, clientHello(serverName))));
    }

    private static IPPacket packet(byte[] raw) {
        return new IPPacket(raw, raw.length);
    }

    private static byte[] ipv4(int protocol, byte[] transport) {
        byte[] out = new byte[IPV4_HEADER_LENGTH + transport.length];
        out[0] = 0x45;
        out[2] = (byte) (out.length >> 8);
        out[3] = (byte) out.length;
        out[6] = 0x40;
        out[8] = 64;
        out[9] = (byte) protocol;
        System.arraycopy(CLIENT_IP, 0, out, 12, 4);
        System.arraycopy(SERVER_IP, 0, out, 16, 4);
        System.arraycopy(transport, 0, out, IPV4_HEADER_LENGTH, transport.length);
        return out;
    }

    private static byte[] udp(int sourcePort, int destinationPort, byte[] payload) {
        byte[] out = new byte[UDP_HEADER_LENGTH + payload.length];
        writeU16(out, 0, sourcePort);
        writeU16(out, 2, destinationPort);
        writeU16(out, 4, out.length);
        System.arraycopy(payload, 0, out, UDP_HEADER_LENGTH, payload.length);
        return out;
    }

    private static byte[] tcp(int sourcePort, int destinationPort, byte[] payload) {
        byte[] out = new byte[20 + payload.length];
        writeU16(out, 0, sourcePort);
        writeU16(out, 2, destinationPort);
        writeU32(out, 4, 1000);
        writeU32(out, 8, 2000);
        out[12] = (byte) (5 << 4);
        out[13] = (byte) IPPacket.FLAG_ACK;
        writeU16(out, 14, 65535);
        System.arraycopy(payload, 0, out, 20, payload.length);
        return out;
    }

    private static byte[] clientHello(String serverName) {
        byte[] name = serverName.getBytes(StandardCharsets.US_ASCII);

        ByteArrayOutputStream extension = new ByteArrayOutputStream();
        writeU16(extension, name.length + 3);
        extension.write(0);
        writeU16(extension, name.length);
        extension.write(name, 0, name.length);
        byte[] serverNameExtension = extension.toByteArray();

        ByteArrayOutputStream extensions = new ByteArrayOutputStream();
        writeU16(extensions, 0x0000);
        writeU16(extensions, serverNameExtension.length);
        extensions.write(serverNameExtension, 0, serverNameExtension.length);
        byte[] allExtensions = extensions.toByteArray();

        ByteArrayOutputStream body = new ByteArrayOutputStream();
        writeU16(body, 0x0303);
        body.write(new byte[32], 0, 32);
        body.write(0);
        writeU16(body, 2);
        writeU16(body, 0x1301);
        body.write(1);
        body.write(0);
        writeU16(body, allExtensions.length);
        body.write(allExtensions, 0, allExtensions.length);
        byte[] helloBody = body.toByteArray();

        ByteArrayOutputStream record = new ByteArrayOutputStream();
        record.write(0x16);
        writeU16(record, 0x0301);
        writeU16(record, helloBody.length + 4);
        record.write(0x01);
        record.write(0);
        writeU16(record, helloBody.length);
        record.write(helloBody, 0, helloBody.length);
        return record.toByteArray();
    }

    private static void writeName(ByteArrayOutputStream out, String domain) {
        for (String label : domain.split("\\.")) {
            byte[] raw = label.getBytes(StandardCharsets.US_ASCII);
            out.write(raw.length);
            out.write(raw, 0, raw.length);
        }
        out.write(0);
    }

    private static void writeU16(ByteArrayOutputStream out, int value) {
        out.write((value >> 8) & 0xFF);
        out.write(value & 0xFF);
    }

    private static void writeU16(byte[] out, int index, int value) {
        out[index] = (byte) (value >> 8);
        out[index + 1] = (byte) value;
    }

    private static void writeU32(byte[] out, int index, long value) {
        out[index] = (byte) (value >> 24);
        out[index + 1] = (byte) (value >> 16);
        out[index + 2] = (byte) (value >> 8);
        out[index + 3] = (byte) value;
    }
}
