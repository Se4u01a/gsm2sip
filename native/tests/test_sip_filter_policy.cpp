#include "sip_filter_policy.hpp"

#include <cstdio>
#include <string>
#include <vector>

namespace {

int g_failures = 0;

void expect(bool cond, const char* expr, int line) {
    if (!cond) {
        std::fprintf(stderr, "FAIL [test_sip_filter_policy.cpp:%d]: %s\n", line, expr);
        ++g_failures;
    }
}

#define EXPECT(expr) expect((expr), #expr, __LINE__)

using gsm2sip::FilterAction;
using gsm2sip::SipFilterPolicy;

void testForeignSourceHandling() {
    SipFilterPolicy policy;
    policy.setAllowedIps({"172.16.10.113"});

    // Foreign non-ACK requests MUST receive stateless 403 Forbidden.
    EXPECT(policy.evaluateIncomingRequest("10.0.0.5", "INVITE") == FilterAction::Respond403);
    EXPECT(policy.evaluateIncomingRequest("10.0.0.5", "OPTIONS") == FilterAction::Respond403);
    EXPECT(policy.evaluateIncomingRequest("10.0.0.5", "MESSAGE") == FilterAction::Respond403);
    EXPECT(policy.evaluateIncomingRequest("10.0.0.5", "BYE") == FilterAction::Respond403);
    EXPECT(policy.evaluateIncomingRequest("10.0.0.5", "CANCEL") == FilterAction::Respond403);
    EXPECT(policy.evaluateIncomingRequest("10.0.0.5", "REGISTER") == FilterAction::Respond403);

    // Foreign ACK MUST be silently dropped (RFC 3261: never reply to ACK).
    EXPECT(policy.evaluateIncomingRequest("10.0.0.5", "ACK") == FilterAction::DropSilent);
    EXPECT(policy.evaluateIncomingRequest("10.0.0.5", " ack ") == FilterAction::DropSilent);
}

void testAllowedServerHandling() {
    SipFilterPolicy policy;
    policy.setAllowedIps({"172.16.10.113", "172.16.10.114"});

    EXPECT(policy.evaluateIncomingRequest("172.16.10.113", "INVITE") == FilterAction::Allow);
    EXPECT(policy.evaluateIncomingRequest("172.16.10.113", "ACK") == FilterAction::Allow);
    EXPECT(policy.evaluateIncomingRequest("172.16.10.113", "BYE") == FilterAction::Allow);
    EXPECT(policy.evaluateIncomingRequest("172.16.10.113", "CANCEL") == FilterAction::Allow);
    EXPECT(policy.evaluateIncomingRequest("172.16.10.113", "UPDATE") == FilterAction::Allow);
    EXPECT(policy.evaluateIncomingRequest("172.16.10.113", "OPTIONS") == FilterAction::Allow);
    EXPECT(policy.evaluateIncomingRequest("172.16.10.114", "INVITE") == FilterAction::Allow);

    // Server SIP MESSAGE MUST get 405 Method Not Allowed (MVP SMS deferred).
    EXPECT(policy.evaluateIncomingRequest("172.16.10.113", "MESSAGE") == FilterAction::Respond405);
    EXPECT(policy.evaluateIncomingRequest("172.16.10.114", "message") == FilterAction::Respond405);
}

void testIpNormalizationAndDynamicUpdate() {
    SipFilterPolicy policy;
    policy.setAllowedIps({"172.16.10.113", "[2001:DB8::1]", "fe80::1%wlan0"});
    EXPECT(policy.allowedIpCount() == 3u);

    // Dual-stack IPv4-mapped IPv6 address must match IPv4 allowlist.
    EXPECT(policy.evaluateIncomingRequest("::ffff:172.16.10.113", "INVITE") == FilterAction::Allow);
    EXPECT(policy.evaluateIncomingRequest("::FFFF:172.16.10.113", "MESSAGE") == FilterAction::Respond405);
    EXPECT(policy.evaluateIncomingRequest("2001:db8::1", "INVITE") == FilterAction::Allow);
    EXPECT(policy.evaluateIncomingRequest("[2001:db8::1]", "INVITE") == FilterAction::Allow);

    // IPv6 scope/zone suffixes (e.g. %wlan0 from Java Inet6Address) must match bare IPv6.
    EXPECT(SipFilterPolicy::normalizeIp("FE80::1%wlan0") == "fe80::1");
    EXPECT(SipFilterPolicy::normalizeIp("[FE80::1%eth0]") == "fe80::1");
    EXPECT(policy.evaluateIncomingRequest("fe80::1", "INVITE") == FilterAction::Allow);
    EXPECT(policy.evaluateIncomingRequest("[FE80::1%rmnet0]", "INVITE") == FilterAction::Allow);

    // Dynamic IP update replaces previous set cleanly.
    policy.setAllowedIps({"192.168.1.10"});
    EXPECT(policy.evaluateIncomingRequest("172.16.10.113", "INVITE") == FilterAction::Respond403);
    EXPECT(policy.evaluateIncomingRequest("192.168.1.10", "INVITE") == FilterAction::Allow);

    // Empty allowlist denies everything safely.
    policy.setAllowedIps({});
    EXPECT(policy.evaluateIncomingRequest("192.168.1.10", "INVITE") == FilterAction::Respond403);
    EXPECT(policy.evaluateIncomingRequest("", "INVITE") == FilterAction::Respond403);
}

void testStripMessageFromAllowHeader() {
    EXPECT(SipFilterPolicy::stripMessageFromAllowHeader(
               "PRACK, INVITE, ACK, BYE, CANCEL, UPDATE, INFO, SUBSCRIBE, NOTIFY, REFER, MESSAGE, OPTIONS") ==
           "PRACK, INVITE, ACK, BYE, CANCEL, UPDATE, INFO, SUBSCRIBE, NOTIFY, REFER, OPTIONS");

    EXPECT(SipFilterPolicy::stripMessageFromAllowHeader("MESSAGE, INVITE, ACK") ==
           "INVITE, ACK");

    EXPECT(SipFilterPolicy::stripMessageFromAllowHeader("INVITE, message") ==
           "INVITE");

    EXPECT(SipFilterPolicy::stripMessageFromAllowHeader("MESSAGE") == "");
    EXPECT(SipFilterPolicy::stripMessageFromAllowHeader("INVITE, ACK, BYE") == "INVITE, ACK, BYE");
}

} // namespace

int main() {
    testForeignSourceHandling();
    testAllowedServerHandling();
    testIpNormalizationAndDynamicUpdate();
    testStripMessageFromAllowHeader();

    if (g_failures > 0) {
        std::fprintf(stderr, "test_sip_filter_policy FAILED (%d failures)\n", g_failures);
        return 1;
    }
    std::printf("test_sip_filter_policy PASSED (4 suites)\n");
    return 0;
}
