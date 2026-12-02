#pragma once

#include <algorithm>
#include <cctype>
#include <mutex>
#include <string>
#include <unordered_set>
#include <vector>

namespace gsm2sip {

enum class FilterAction {
    Allow,
    DropSilent,  // Foreign ACK: consume silently, do NOT reply or pass to stack
    Respond403,  // Foreign non-ACK request: stateless 403 Forbidden
    Respond405   // Server MESSAGE: stateless 405 Method Not Allowed + Allow (no MESSAGE)
};

/**
 * Pure, host-testable policy for the PJSIP pre-transaction filter module.
 *
 * Thread-safe: server IP list can be updated dynamically (e.g. DNS refresh / IP change)
 * while SIP worker threads evaluate incoming requests concurrently.
 */
class SipFilterPolicy {
public:
    void setAllowedIps(const std::vector<std::string>& ips) {
        std::unordered_set<std::string> next;
        for (const auto& raw : ips) {
            const std::string norm = normalizeIp(raw);
            if (!norm.empty()) {
                next.insert(norm);
            }
        }
        std::lock_guard<std::mutex> lock(mu_);
        allowedIps_.swap(next);
    }

    bool isAllowedIp(const std::string& rawIp) const {
        const std::string norm = normalizeIp(rawIp);
        if (norm.empty()) {
            return false;
        }
        std::lock_guard<std::mutex> lock(mu_);
        return allowedIps_.find(norm) != allowedIps_.end();
    }

    size_t allowedIpCount() const {
        std::lock_guard<std::mutex> lock(mu_);
        return allowedIps_.size();
    }

    FilterAction evaluateIncomingRequest(const std::string& srcIp, const std::string& method) const {
        const std::string upperMethod = toUpperTrimmed(method);
        if (!isAllowedIp(srcIp)) {
            if (upperMethod == "ACK") {
                return FilterAction::DropSilent;
            }
            return FilterAction::Respond403;
        }
        if (upperMethod == "MESSAGE") {
            return FilterAction::Respond405;
        }
        return FilterAction::Allow;
    }

    static bool isMessageToken(const std::string& token) {
        return toUpperTrimmed(token) == "MESSAGE";
    }

    /**
     * Removes MESSAGE from a comma-separated SIP Allow header value while
     * preserving the order of remaining methods.
     */
    static std::string stripMessageFromAllowHeader(const std::string& allowValue) {
        std::string out;
        size_t pos = 0;
        while (pos <= allowValue.size()) {
            const size_t comma = allowValue.find(',', pos);
            const size_t end = (comma == std::string::npos) ? allowValue.size() : comma;
            const std::string token = trim(allowValue.substr(pos, end - pos));
            if (!token.empty() && !isMessageToken(token)) {
                if (!out.empty()) {
                    out += ", ";
                }
                out += token;
            }
            if (comma == std::string::npos) {
                break;
            }
            pos = comma + 1;
        }
        return out;
    }

    static std::string normalizeIp(const std::string& raw) {
        std::string s = trim(raw);
        if (s.size() >= 2 && s.front() == '[' && s.back() == ']') {
            s = s.substr(1, s.size() - 2);
        }
        // Strip IPv6 zone/scope suffix (e.g. "fe80::1%wlan0" -> "fe80::1") so Java
        // Inet6Address.getHostAddress() matches PJSIP rdata->pkt_info.src_name.
        const size_t pct = s.find('%');
        if (pct != std::string::npos) {
            s.erase(pct);
            s = trim(s);
        }
        // Strip IPv4-mapped IPv6 prefix "::ffff:" if present so dual-stack sockets match IPv4.
        std::string lower = toLower(s);
        constexpr const char* kV4MappedPrefix = "::ffff:";
        if (lower.rfind(kV4MappedPrefix, 0) == 0 && lower.find('.') != std::string::npos) {
            lower.erase(0, 7);
        }
        return lower;
    }

private:
    static std::string trim(const std::string& s) {
        size_t first = 0;
        while (first < s.size() && std::isspace(static_cast<unsigned char>(s[first]))) {
            ++first;
        }
        size_t last = s.size();
        while (last > first && std::isspace(static_cast<unsigned char>(s[last - 1]))) {
            --last;
        }
        return s.substr(first, last - first);
    }

    static std::string toUpperTrimmed(const std::string& s) {
        std::string res = trim(s);
        std::transform(res.begin(), res.end(), res.begin(), [](unsigned char c) {
            return static_cast<char>(std::toupper(c));
        });
        return res;
    }

    static std::string toLower(const std::string& s) {
        std::string res = s;
        std::transform(res.begin(), res.end(), res.begin(), [](unsigned char c) {
            return static_cast<char>(std::tolower(c));
        });
        return res;
    }

    mutable std::mutex mu_;
    std::unordered_set<std::string> allowedIps_;
};

} // namespace gsm2sip
