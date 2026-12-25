// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import androidx.annotation.MainThread
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.util.WeakHashMap

/** Exactly one policy goes to the call engine. Once accepted, a relay-only
 * decision can never turn into direct calling or connection discovery. */
internal enum class DirectCallRoute {
    Direct, Discover, RelayOnly;

    val relayOnly get() = this == RelayOnly
    val allowStun get() = this == Discover

    fun constrain(requireRelay: Boolean): DirectCallRoute = if (requireRelay) RelayOnly else this
    fun canStart(relayAvailable: Boolean?): Boolean = !relayOnly || relayAvailable == true

    companion object {
        fun choose(discover: Boolean, requireRelay: Boolean) = when {
            requireRelay -> RelayOnly
            discover -> Discover
            else -> Direct
        }
    }
}

/** The ringing card and the in-app dialog share only this one-call choice.
 * A locked screen may increase privacy, never turn it off. */
@MainThread
internal class DirectCallPrivacy(initialRelay: Boolean) {
    var selected by mutableStateOf(initialRelay)
        private set

    fun select(value: Boolean, alwaysRelay: Boolean, locked: Boolean) {
        if (value || (!alwaysRelay && !locked)) selected = value
    }

    fun route(discover: Boolean, alwaysRelay: Boolean) =
        DirectCallRoute.choose(discover, selected || alwaysRelay)
}

/** The repository keeps an invitation alive while ringing. This registry must
 * not keep its media keys, caller, room or call ID alive after it is released. */
@MainThread
internal class DirectCallChoices {
    private val choices = WeakHashMap<MessengerCallInvite, DirectCallPrivacy>()

    fun forInvite(invite: MessengerCallInvite, alwaysRelay: Boolean): DirectCallPrivacy =
        choices.getOrPut(invite) { DirectCallPrivacy(alwaysRelay) }

    fun requiresRelay(invite: MessengerCallInvite): Boolean = choices[invite]?.selected == true
}
