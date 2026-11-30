#pragma once

#include <string>
#include <vector>

namespace gsm2sip {

/**
 * Installs the gsm2sip PJSIP security & RFC 3261 filter module at priority
 * PJSIP_MOD_PRIORITY_TSX_LAYER - 1 (must be called after libInit and BEFORE
 * creating transports).
 *
 * Also enables pjsip_cfg()->endpt.use_compact_form = PJ_TRUE so INVITE packets
 * stay compact (< 1300 bytes over UDP when possible).
 *
 * Returns 0 (PJ_SUCCESS) on success, or a PJSIP status code on failure.
 */
int installSipFilter(const std::vector<std::string>& allowedServerIps);

/**
 * Thread-safely updates the allowed SIP server IP addresses.
 */
void updateAllowedServerIps(const std::vector<std::string>& allowedServerIps);

/**
 * Unregisters the filter module (safe to call even if not installed).
 */
void uninstallSipFilter();

/**
 * Returns true if the filter module is currently registered with pjsua endpoint.
 */
bool isSipFilterInstalled();

} // namespace gsm2sip
