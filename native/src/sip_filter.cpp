#include "sip_filter.hpp"
#include "sip_filter_policy.hpp"

#include <pjsua-lib/pjsua.h>

#include <atomic>
#include <cstring>

namespace gsm2sip {
namespace {

SipFilterPolicy g_policy;
std::atomic<bool> g_installed{false};

pj_status_t stripMessageFromAllowInTx(pjsip_tx_data* tdata) {
    if (!tdata || !tdata->msg) {
        return PJ_SUCCESS;
    }

    bool modified = false;
    pjsip_hdr* hdr = static_cast<pjsip_hdr*>(
        pjsip_msg_find_hdr(tdata->msg, PJSIP_H_ALLOW, nullptr));
    while (hdr) {
        pjsip_hdr* nextHdr = hdr->next;
        auto* allow = reinterpret_cast<pjsip_allow_hdr*>(hdr);
        unsigned writeIdx = 0;
        for (unsigned i = 0; i < allow->count; ++i) {
            if (pj_stricmp2(&allow->values[i], "MESSAGE") == 0) {
                modified = true;
                continue;
            }
            if (writeIdx != i) {
                allow->values[writeIdx] = allow->values[i];
            }
            ++writeIdx;
        }
        allow->count = writeIdx;
        if (allow->count == 0) {
            pj_list_erase(hdr);
            modified = true;
        }

        if (nextHdr == &tdata->msg->hdr) {
            break;
        }
        hdr = static_cast<pjsip_hdr*>(
            pjsip_msg_find_hdr(tdata->msg, PJSIP_H_ALLOW, nextHdr));
    }

    if (modified) {
        pjsip_tx_data_invalidate_msg(tdata);
    }
    return PJ_SUCCESS;
}

void appendFilteredAllowHeader(pjsip_endpoint* endpt, pj_pool_t* pool, pjsip_hdr* hdrList) {
    pjsip_allow_hdr* allow = pjsip_allow_hdr_create(pool);
    const pjsip_allow_hdr* cap = reinterpret_cast<const pjsip_allow_hdr*>(
        pjsip_endpt_get_capability(endpt, PJSIP_H_ALLOW, nullptr));
    if (cap) {
        for (unsigned i = 0; i < cap->count && allow->count < PJSIP_GENERIC_ARRAY_MAX_COUNT; ++i) {
            if (pj_stricmp2(&cap->values[i], "MESSAGE") == 0) {
                continue;
            }
            pj_strdup(pool, &allow->values[allow->count++], &cap->values[i]);
        }
    }
    if (allow->count == 0) {
        static const char* kFallbackMethods[] = {
            "INVITE", "ACK", "BYE", "CANCEL", "UPDATE", "OPTIONS", "PRACK", "NOTIFY"
        };
        for (const char* m : kFallbackMethods) {
            pj_strdup2(pool, &allow->values[allow->count++], m);
        }
    }
    pj_list_push_back(hdrList, allow);
}

pj_bool_t onRxRequest(pjsip_rx_data* rdata) {
    if (!rdata || !rdata->msg_info.msg) {
        return PJ_FALSE;
    }
    if (rdata->msg_info.msg->type != PJSIP_REQUEST_MSG) {
        return PJ_FALSE;
    }

    const std::string srcIp(rdata->pkt_info.src_name);
    const pj_str_t& methodStr = rdata->msg_info.msg->line.req.method.name;
    const std::string method(methodStr.ptr ? methodStr.ptr : "",
                             methodStr.slen > 0 ? static_cast<size_t>(methodStr.slen) : 0u);

    const FilterAction action = g_policy.evaluateIncomingRequest(srcIp, method);
    if (action == FilterAction::Allow) {
        return PJ_FALSE;
    }

    if (action == FilterAction::DropSilent) {
        PJ_LOG(4, ("gsm2sip-filter", "Dropping foreign ACK from %s", srcIp.c_str()));
        return PJ_TRUE;
    }

    pjsip_endpoint* endpt = pjsua_get_pjsip_endpt();
    if (!endpt) {
        return PJ_TRUE;
    }

    if (action == FilterAction::Respond403) {
        PJ_LOG(3, ("gsm2sip-filter", "Rejecting foreign %s from %s with stateless 403",
                   method.c_str(), srcIp.c_str()));
        pj_str_t reason = pj_str(const_cast<char*>("Forbidden"));
        pjsip_endpt_respond_stateless(endpt, rdata, PJSIP_SC_FORBIDDEN, &reason, nullptr, nullptr);
        return PJ_TRUE;
    }

    // FilterAction::Respond405 (MESSAGE from configured server)
    PJ_LOG(4, ("gsm2sip-filter", "Rejecting SIP MESSAGE from %s with 405 Method Not Allowed",
               srcIp.c_str()));
    pjsip_hdr hdrList;
    pj_list_init(&hdrList);
    appendFilteredAllowHeader(endpt, rdata->tp_info.pool, &hdrList);
    pj_str_t reason = pj_str(const_cast<char*>("Method Not Allowed"));
    pjsip_endpt_respond_stateless(endpt, rdata, PJSIP_SC_METHOD_NOT_ALLOWED,
                                  &reason, &hdrList, nullptr);
    return PJ_TRUE;
}

pj_status_t onTxRequest(pjsip_tx_data* tdata) {
    return stripMessageFromAllowInTx(tdata);
}

pj_status_t onTxResponse(pjsip_tx_data* tdata) {
    return stripMessageFromAllowInTx(tdata);
}

pj_status_t onUnload() {
    // Per PJSIP sip_endpoint.c::unload_module(), module MUST NOT touch mod->id here;
    // PJSIP clears endpt->modules[mod->id] and resets mod->id = -1 after unload() returns.
    g_installed.store(false, std::memory_order_release);
    return PJ_SUCCESS;
}

pjsip_module g_filterModule = {
    nullptr, nullptr,                               // prev, next
    {const_cast<char*>("mod-gsm2sip-filter"), 18},  // name
    -1,                                             // id
    PJSIP_MOD_PRIORITY_TSX_LAYER - 1,               // priority: BEFORE transaction layer
    nullptr,                                        // load
    nullptr,                                        // start
    nullptr,                                        // stop
    &onUnload,                                      // unload
    &onRxRequest,                                   // on_rx_request
    nullptr,                                        // on_rx_response
    &onTxRequest,                                   // on_tx_request
    &onTxResponse,                                  // on_tx_response
    nullptr                                         // on_tsx_state
};

} // namespace

int installSipFilter(const std::vector<std::string>& allowedServerIps) {
    g_policy.setAllowedIps(allowedServerIps);

    // Always use standard full SIP header names (Via, From, To, Call-ID, Contact,
    // Content-Type, Content-Length) rather than RFC 3261 1-letter compact forms.
    // Requests exceeding PJSIP_UDP_SIZE_THRESHOLD (1300 bytes) fail over to TCP.
    pjsip_cfg()->endpt.use_compact_form = PJ_FALSE;

    if (g_installed.load(std::memory_order_acquire)) {
        return PJ_SUCCESS;
    }

    pjsip_endpoint* endpt = pjsua_get_pjsip_endpt();
    if (!endpt) {
        return PJ_EINVALIDOP;
    }

    g_filterModule.id = -1;
    const pj_status_t st = pjsip_endpt_register_module(endpt, &g_filterModule);
    if (st == PJ_SUCCESS) {
        g_installed.store(true, std::memory_order_release);
    }
    return static_cast<int>(st);
}

void updateAllowedServerIps(const std::vector<std::string>& allowedServerIps) {
    g_policy.setAllowedIps(allowedServerIps);
}

void uninstallSipFilter() {
    if (!g_installed.exchange(false, std::memory_order_acq_rel)) {
        return;
    }
    pjsip_endpoint* endpt = pjsua_get_pjsip_endpt();
    if (endpt && g_filterModule.id >= 0) {
        pjsip_endpt_unregister_module(endpt, &g_filterModule);
    }
}

bool isSipFilterInstalled() {
    return g_installed.load(std::memory_order_acquire);
}

} // namespace gsm2sip
