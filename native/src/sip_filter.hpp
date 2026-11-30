#pragma once

#include <string>
#include <vector>

namespace gsm2sip {

/**
 * Installs the gsm2sip PJSIP security & RFC 3261 filter module at priority
 * PJSIP_MOD_PRIORITY_TSX_LAYER - 1 (must be called after libInit and BEFORE
 * creating transports).
 *
 * Explicitly disables RFC 3261 compact header names
 * (pjsip_cfg()->endpt.use_compact_form = PJ_FALSE) so all SIP messages use full
 * standard header names (Via, From, To, Call-ID, Contact, Content-Type,
 * Content-Length); requests exceeding 1300 bytes fail over to TCP.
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
