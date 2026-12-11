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

import android.content.Context;
import android.content.res.Resources;
import android.icu.text.IDNA;

import com.elvishew.xlog.XLog;

import org.fptn.vpn.R;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.zip.GZIPInputStream;

public class DomainBlocker {
    private static final String TAG = DomainBlocker.class.getSimpleName();

    // R.raw.blocklist → src/main/res/raw/blocklist.gz
    private static final int NULL_ROUTE_TTL_SECONDS = 600;
    private static final byte[] LOOPBACK_IPV4 = {127, 0, 0, 1};
    private static final byte[] LOOPBACK_IPV6 = {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1};

    private static final int[] SPLIT_TUNNEL_DOMAIN_ARRAYS = {R.array.split_tunnel_domains};

    private final Set<String> blockedDomains;
    private final Set<String> userBlockedDomains;
    private final Set<String> allowedDomains;
    private final boolean advancedModeEnabled;

    public DomainBlocker(Context context, boolean adBlockEnabled, String domainBlacklist,
                         boolean blockDetectorDomains, boolean advancedModeEnabled) {
        this.advancedModeEnabled = advancedModeEnabled;
        blockedDomains = new HashSet<>();
        userBlockedDomains = parseDomainBlacklist(domainBlacklist, advancedModeEnabled);
        allowedDomains = new HashSet<>();
        for (String domain : context.getResources().getStringArray(R.array.allowed_domains)) {
            String d = normalizeDomain(domain);
            if (d != null && d.contains(".")) {
                allowedDomains.add(d);
            }
        }
        if (adBlockEnabled) {
            blockedDomains.addAll(loadBlocklist(context));
        }
        blockedDomains.addAll(userBlockedDomains);
        if (blockDetectorDomains) {
            for (int arrayId : SPLIT_TUNNEL_DOMAIN_ARRAYS) {
                for (String domain : context.getResources().getStringArray(arrayId)) {
                    String d = normalizeDomain(domain);
                    if (d != null && d.contains(".")) {
                        blockedDomains.add(d);
                    }
                }
            }
        }
        XLog.tag(TAG).i("Blocklist DNS loaded [domains=%d, allowed=%d, advanced=%b]",
                blockedDomains.size(), allowedDomains.size(), advancedModeEnabled);
    }

    // Parses a user-entered domain list: newline/comma separated, optional
    // "domain:" prefix (fptn desktop config format), invalid entries ignored.
    private static Set<String> parseDomainBlacklist(String text, boolean advancedModeEnabled) {
        Set<String> domains = new HashSet<>();
        if (text == null) {
            return domains;
        }
        for (String entry : text.split("[\\n,]")) {
            String domain = normalizeDomainRule(entry, advancedModeEnabled);
            if (domain != null) {
                domains.add(domain);
            } else if (!entry.trim().isEmpty()) {
                XLog.tag(TAG).w("Domain blacklist: ignoring invalid entry [%s]", entry.trim());
            }
        }
        return domains;
    }

    private static String normalizeDomainRule(String rule, boolean advancedModeEnabled) {
        if (rule == null) {
            return null;
        }
        String domain = rule.trim().toLowerCase(Locale.ROOT);
        if (domain.startsWith("domain:")) {
            domain = domain.substring("domain:".length()).trim();
        }
        if (advancedModeEnabled && domain.startsWith(".")) {
            domain = domain.substring(1);
        }
        domain = normalizeDomain(domain);
        if (domain == null || (!advancedModeEnabled && !domain.contains("."))) {
            return null;
        }
        if (!advancedModeEnabled) {
            return domain;
        }

        IDNA.Info info = new IDNA.Info();
        StringBuilder ascii = IdnaHolder.INSTANCE.nameToASCII(domain, new StringBuilder(), info);
        return info.hasErrors() || ascii.length() == 0 ? null : ascii.toString().toLowerCase(Locale.ROOT);
    }

    public static String normalizeDomain(String domain) {
        if (domain == null) {
            return null;
        }
        String normalized = domain.trim().toLowerCase(Locale.ROOT);
        if (normalized.endsWith(".")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized.isEmpty() ? null : normalized;
    }

    private static class IdnaHolder {
        private static final IDNA INSTANCE = IDNA.getUTS46Instance(IDNA.NONTRANSITIONAL_TO_ASCII
                | IDNA.USE_STD3_RULES | IDNA.CHECK_BIDI | IDNA.CHECK_CONTEXTJ);
    }

    // Returns 127.0.0.1 (A) or ::1 (AAAA) so SDK gets a "successful" DNS response,
    // attempts TCP connect to loopback, gets connection refused, and does NOT fall back to DoH.
    public byte[] processPacket(IPPacket packet) {
        if (!packet.isDnsQuery()) {
            return null;
        }
        final String domain = packet.getDnsDomain();
        if (domain == null || !isDomainBlocked(domain)) {
            return null;
        }

        XLog.tag(TAG).i("Blocked DNS query [domain=%s]", domain);
        DnsRecordType type = packet.getDnsQueryType();
        return switch (type) {
            case A -> packet.buildDnsAnswer(type, LOOPBACK_IPV4, NULL_ROUTE_TTL_SECONDS);
            case AAAA -> packet.buildDnsAnswer(type, LOOPBACK_IPV6, NULL_ROUTE_TTL_SECONDS);
            default -> packet.buildDnsNxDomain();
        };
    }

    public byte[] blockBySni(IPPacket packet) {
        String sni = packet.getSni();
        if (sni == null || !isDomainBlocked(sni)) {
            return null;
        }
        XLog.tag(TAG).i("Blocked TLS connection [sni=%s]", sni);
        return IPPacket.buildTcp(packet, packet.getAcknowledgment(),
                packet.getSequence() + packet.getPayloadLength(),
                IPPacket.FLAG_RST | IPPacket.FLAG_ACK, 0, null, 0, 0);
    }

    // Used for split-tunnel bypass lists, which are NOT gated by advanced mode:
    // a bare TLD rule ("com") must never match, otherwise one stray entry would
    // bypass the whole zone. Bare-zone blocking lives in isDomainBlocked only.
    public static boolean matches(Set<String> rules, String domain) {
        String d = normalizeDomain(domain);
        if (d == null) {
            return false;
        }
        while (d.contains(".")) {
            if (rules.contains(d)) {
                return true;
            }
            d = d.substring(d.indexOf('.') + 1);
        }
        return false;
    }

    // Checks domain, all parent domains, AND the bare TLD against blocklist.
    // e.g. "sub.ads.example.com" matches if "ads.example.com", "example.com", or "com" is blocked.
    // The most specific rule wins; user rules win a tie against the built-in allowlist.
    boolean isDomainBlocked(String domain) {
        String d = normalizeDomain(domain);
        if (d == null) return false;
        while (d.contains(".")) {
            if (userBlockedDomains.contains(d)) return true;
            if (allowedDomains.contains(d)) return false;
            if (blockedDomains.contains(d)) return true;
            int dot = d.indexOf('.');
            d = d.substring(dot + 1);
        }
        // Bare TLD check — only active in advanced mode to avoid false positives
        if (advancedModeEnabled) {
            if (userBlockedDomains.contains(d)) return true;
            if (allowedDomains.contains(d)) return false;
            if (blockedDomains.contains(d)) return true;
        }
        return false;
    }

    private Set<String> loadBlocklist(Context context) {
        try (InputStream is = context.getResources().openRawResource(R.raw.blocklist);
             GZIPInputStream gzis = new GZIPInputStream(is);
             BufferedReader reader = new BufferedReader(new InputStreamReader(gzis))) {

            Set<String> domains = new HashSet<>();
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isEmpty() || line.charAt(0) == '#' || line.charAt(0) == '!') {
                    continue;
                }
                int commentIdx = line.indexOf('#');
                if (commentIdx >= 0) {
                    line = line.substring(0, commentIdx);
                }
                line = line.trim().toLowerCase(Locale.ROOT);
                if (line.isEmpty()) {
                    continue;
                }

                // Hosts format: "0.0.0.0 domain.com" or "127.0.0.1 domain.com"
                // Plain format: "domain.com"
                String domain;
                int space = line.indexOf(' ');
                if (space < 0) {
                    space = line.indexOf('\t');
                }
                if (space >= 0) {
                    domain = line.substring(space + 1).trim();
                } else {
                    domain = line;
                }
                domain = normalizeDomain(domain);
                if (domain == null || !domain.contains(".") || domain.equals("0.0.0.0")) {
                    continue;
                }
                domains.add(domain);
            }
            return domains;
        } catch (OutOfMemoryError e) {
            XLog.tag(TAG).w("Not enough memory to load blocklist — ad blocking inactive");
            return Collections.emptySet();
        } catch (IOException | Resources.NotFoundException e) {
            XLog.tag(TAG).w("Blocklist not found — ad blocking inactive: %s", e.getMessage());
            return Collections.emptySet();
        }
    }
}
