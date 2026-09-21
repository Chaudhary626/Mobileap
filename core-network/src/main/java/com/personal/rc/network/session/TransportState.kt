package com.personal.rc.network.session

/**
 * Lifecycle states of an authenticated secure transport session.
 */
enum class TransportState {
    DISCONNECTED,
    CONNECTING,
    AUTHENTICATING,
    AUTHENTICATED,
    ESTABLISHED,
    REKEYING,
    CLOSING,
    FAILED
}
