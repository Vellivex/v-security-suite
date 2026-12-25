// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import org.junit.Assert.*
import org.junit.Test

class MessengerCallPrivacyTest {
    private fun invite(video: Boolean) =
        newMessengerCallInvite("!call:example.test", "@a:example.test", "@b:example.test", video)

    @Test fun onlyAnExplicitDiscoveryChoiceCanContactDiscoveryServers() {
        for (discover in listOf(false, true)) {
            for (saved in listOf(false, true)) {
                for (selected in listOf(false, true)) {
                    val privacy = DirectCallPrivacy(selected)
                    val route = privacy.route(discover, saved)
                    assertEquals(saved || selected, route.relayOnly)
                    assertEquals(discover && !saved && !selected, route.allowStun)
                    assertFalse(route.relayOnly && route.allowStun)
                    assertEquals(!route.relayOnly, route.canStart(null))
                    assertEquals(!route.relayOnly, route.canStart(false))
                    assertTrue(route.canStart(true))
                }
            }
        }
    }

    @Test fun answerAndPermissionResultsKeepTheReviewedRelayEvenIfPreferencesChange() {
        for (video in listOf(false, true)) {
            val invite = invite(video)
            for (withoutCamera in if (video) listOf(false, true) else listOf(false)) {
                val accepted = AcceptedCall(invite, allowStun = true, withoutCamera = withoutCamera,
                    requireRelay = true)
                assertEquals(video && !withoutCamera, accepted.wantsCamera)
                assertEquals(DirectCallRoute.RelayOnly, accepted.route)
                assertFalse(accepted.allowStun)
                assertFalse(accepted.route.constrain(false).canStart(false))
                assertEquals(DirectCallRoute.RelayOnly, accepted.route.constrain(false))
            }
        }
    }

    @Test fun aNewDeviceRequirementCanTightenButNeverRelaxTheReviewedRoute() {
        val accepted = AcceptedCall(invite(false), allowStun = true)
        assertEquals(DirectCallRoute.Discover, accepted.route)
        val stricter = accepted.route.constrain(true)
        assertEquals(DirectCallRoute.RelayOnly, stricter)
        assertFalse(stricter.allowStun)
        assertEquals(stricter, stricter.constrain(false))
        assertFalse(stricter.canStart(null))
        assertFalse(stricter.canStart(false))
    }

    @Test fun ringingNotificationAndInAppAnswerShareOnlyTheSameInvitation() {
        val live = invite(true)
        val redial = invite(true)
        val choices = DirectCallChoices()
        val card = choices.forInvite(live, false)
        card.select(true, alwaysRelay = false, locked = true)
        assertTrue(choices.requiresRelay(live))
        assertSame(card, choices.forInvite(live, false))
        assertEquals(DirectCallRoute.RelayOnly, card.route(discover = true, alwaysRelay = false))
        assertFalse(choices.requiresRelay(redial))
        assertFalse(choices.forInvite(redial, false).selected)
        assertFalse(choices.requiresRelay(live.copy(callee = "@c:example.test")))
        assertTrue(choices.requiresRelay(live))
    }

    @Test fun lockScreenAndSavedRequirementCannotBeUsedToUncheckRelayProtection() {
        val privacy = DirectCallPrivacy(true)
        privacy.select(false, alwaysRelay = false, locked = true)
        assertTrue(privacy.selected)
        privacy.select(false, alwaysRelay = true, locked = false)
        assertTrue(privacy.selected)
        privacy.select(false, alwaysRelay = false, locked = false)
        assertFalse(privacy.selected)
        assertEquals(DirectCallRoute.Direct, privacy.route(discover = false, alwaysRelay = false))
        assertEquals(DirectCallRoute.Discover, privacy.route(discover = true, alwaysRelay = false))
    }
}
