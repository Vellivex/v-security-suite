// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import org.json.JSONObject

/**
 * In-process adapter for isolated Android SDK namespaces on the local test homeserver.
 * Implementations, the synthetic signing pin and all identity aliases exist only in androidTest.
 * Neither a URL nor a session credential crosses this boundary.
 */
internal interface SealedTestMailbox {
    fun manage(operation: String, owner: String, device: String, payload: JSONObject): JSONObject
    fun deposit(payload: JSONObject)
    fun snapshot(previous: String?): TransparencySnapshot
    fun syntheticLogId(localId: String): String
}
