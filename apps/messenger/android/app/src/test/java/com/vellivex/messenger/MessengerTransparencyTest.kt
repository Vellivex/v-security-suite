// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Synthetic, public test vectors from vellivex_transparency.py and a separate witness key.
 * Fixtures contain no private signing keys. The application never reads these values. */
class MessengerTransparencyTest {
    private val account = "@vx_" + "1".repeat(32) + ":messenger.vellivex.com"
    private val other = "@vx_" + "2".repeat(32) + ":messenger.vellivex.com"
    private val third = "@vx_" + "3".repeat(32) + ":messenger.vellivex.com"
    private val time = 1_900_000_000L
    private val operator = "messenger.vellivex.com/keys/v1+55668213+AaLipfpxikc1JwJo3RY00UZwIA9bUVnLdLjaroLwkEek"
    private val witness = "independent.test/one+694c8c14+BHKzmjLcEBJcQMzOTNyBylyrfBeBGNEpqN3bCLJkf614"
    private val key = "jeCl7wEOK/qEAkKSTtqhesuodNS8B16/wBYB13jHCMw"
    private val changed = "VA2THjkqJOEJs7S6oq1k2Ct/FN7w8co+6uPE3Fl7n64"
    private val local = MessengerTransparency(operator)
    private val publicCheck = MessengerTransparency(operator, witness)
    private val empty = response("messenger.vellivex.com/keys/v1\n0\n47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU=\n\n— messenger.vellivex.com/keys/v1 VWaCEwjlRpUJX+iszG2Cj3DnMqinvX0QqgCt9CgbqN0ZjLSdXJxszf6nhnQ6GdN8YS9dvpkAvptKCtUsR5+Hvd6syg8=\n", "")
    private val first = response("messenger.vellivex.com/keys/v1\n1\nBgjYYeIc1DvFPu2sMm5k7KfKcO/c0Z9mvPZO5UKNA1k=\n\n— messenger.vellivex.com/keys/v1 VWaCE/lONU6UwWizJwPQiT8h5DGefZP99mdx7z5zFR0BAzwxo0YmmPjgkaGTHZzb90cZeM2l+lmhoU6zztuw0ghykAI=\n", "AdVMYD2DmxmATxvS6+415UttfSwmPGECTEofKnmsy55ZGJTQ7CZgTiT42ismbPeKrAP24tLas0imr+MqxgADv4w=")
    private val second = response("messenger.vellivex.com/keys/v1\n2\naiWkvcck6VMQqYaOd/RLMS2bfbVvsSLP5cDmw8Z70wM=\n\n— messenger.vellivex.com/keys/v1 VWaCEx6TOYnh8e+znGsM8aXzGihpH+mAHufyAsEaeqHeT3EyheMjHaNPUvdtwE1kpfLHJSueBiND31KTcBlMCZtO6Qc=\n", "AdVMYD2DmxmATxvS6+415UttfSwmPGECTEofKnmsy55ZGJTQ7CZgTiT42ismbPeKrAP24tLas0imr+MqxgADv4wB1qK6fGt/GDczCM6nnIwItG8NmZFnqBf+usAa0i1o455AMYY8R5hPdgoDmvGFtlbNaCC/yEbUU1kGi7HWCIvzFA==")
    private val revoked = response("messenger.vellivex.com/keys/v1\n3\nvuCIXDCL9Zwzk/isXjcoRf2UV1+6XCTg0pEovWxfFX4=\n\n— messenger.vellivex.com/keys/v1 VWaCE91d8pnHcvP4fzKnf67Qiq0H0nt6Q9i+2tKw7W76M4ByGpChAzfeW+9ql+pluY4Gl4S0skLdVfT+O/67lOTgWQg=\n", "AdVMYD2DmxmATxvS6+415UttfSwmPGECTEofKnmsy55ZGJTQ7CZgTiT42ismbPeKrAP24tLas0imr+MqxgADv4wB1qK6fGt/GDczCM6nnIwItG8NmZFnqBf+usAa0i1o455AMYY8R5hPdgoDmvGFtlbNaCC/yEbUU1kGi7HWCIvzFALVTGA9g5sZgE8b0uvuNeVLbX0sJjxhAkxKHyp5rMueWQAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA")
    private val divergent = response("messenger.vellivex.com/keys/v1\n1\nAKx0FDD303q8Qt6EiKhve0Ic2B5ehZsi3XYfQNkyiNc=\n\n— messenger.vellivex.com/keys/v1 VWaCE+5Rr69baOo7cOrITtu6i+CQ8+DcgxLqsNFSCYKZqKFFyGCjsgoyd9rA/zVRlWz+AQodndEpxJv0BuOVib7LTgI=\n", "AdVMYD2DmxmATxvS6+415UttfSwmPGECTEofKnmsy55ZyOhsLZwl0SoWOIW8Hrogz08pklz2SShOEL5zFQKDAPs=")
    private val signed = response("messenger.vellivex.com/keys/v1\n2\naiWkvcck6VMQqYaOd/RLMS2bfbVvsSLP5cDmw8Z70wM=\n\n— messenger.vellivex.com/keys/v1 VWaCEx6TOYnh8e+znGsM8aXzGihpH+mAHufyAsEaeqHeT3EyheMjHaNPUvdtwE1kpfLHJSueBiND31KTcBlMCZtO6Qc=\n— independent.test/one aUyMFAAAAABxP7MAHvWfIgc43DCGR8CNkjys/90VSJcBEjaFVMckqR7HdnZlvGfEnfIkQuj5EV/PQAIHwtk/jkwkHeztbc9sTWfdAw==\n", "AdVMYD2DmxmATxvS6+415UttfSwmPGECTEofKnmsy55ZGJTQ7CZgTiT42ismbPeKrAP24tLas0imr+MqxgADv4wB1qK6fGt/GDczCM6nnIwItG8NmZFnqBf+usAa0i1o455AMYY8R5hPdgoDmvGFtlbNaCC/yEbUU1kGi7HWCIvzFA==")
    private val duplicate = response("messenger.vellivex.com/keys/v1\n2\nKi+MCxEDBpkMZ1BaSfO2bYF62NkNAa+wN2ynd43/CHQ=\n\n— messenger.vellivex.com/keys/v1 VWaCE6Lldmf5Jp0c/C9lf8cPCAtLBgkqgONFqzUXd6CI6yk/uyvm8JL9Kqt0gpeNEcz8gOnHATyO688KE04jNaXKkw8=\n", "AdVMYD2DmxmATxvS6+415UttfSwmPGECTEofKnmsy55ZGJTQ7CZgTiT42ismbPeKrAP24tLas0imr+MqxgADv4wB1UxgPYObGYBPG9Lr7jXlS219LCY8YQJMSh8qeazLnlkYlNDsJmBOJPjaKyZs94qsA/bi0tqzSKav4yrGAAO/jA==")
    private val rotated = response("messenger.vellivex.com/keys/v1\n4\nuUI/rRge2HvGljYoDn9a4qz3ZvGadEhyYhlXlGkObPE=\n\n— messenger.vellivex.com/keys/v1 VWaCE85+eOQ/kuF+eIupzeS46UE/r8W2PUtaiq7oAW3fufZhqoJnaIJajmPxIUyu0IiMO4bLqbFjk9w2LPlpibhf+Qw=\n", "AdVMYD2DmxmATxvS6+415UttfSwmPGECTEofKnmsy55ZGJTQ7CZgTiT42ismbPeKrAP24tLas0imr+MqxgADv4wB1qK6fGt/GDczCM6nnIwItG8NmZFnqBf+usAa0i1o455AMYY8R5hPdgoDmvGFtlbNaCC/yEbUU1kGi7HWCIvzFALVTGA9g5sZgE8b0uvuNeVLbX0sJjxhAkxKHyp5rMueWQAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAdVMYD2DmxmATxvS6+415UttfSwmPGECTEofKnmsy55ZyOhsLZwl0SoWOIW8Hrogz08pklz2SShOEL5zFQKDAPs=")
    private val unknown = "other.test+9713f5c7+BE2EKxm/Ub60tFeG3iHb57cInhigCWnQ09P7+x7SX+gk"

    private fun response(note: String, raw: String) =
        JSONObject().put("checkpoint", note).put("leaves", raw)

    private val JSONObject.note get() = getString("checkpoint")
    private val JSONObject.raw get() = getString("leaves")
    private fun rejects(reason: TransparencyProblem, action: () -> Unit) {
        val failure = assertThrows(TransparencyFailure::class.java) { action() }
        assertEquals(reason, failure.reason)
    }

    @Test fun requiredWitnessCoversEveryParticipant() {
        for (entry in TransparencyStatus.values()) {
            for (witnessed in listOf(true, false)) {
                assertEquals(entry == TransparencyStatus.Match && witnessed,
                    acceptableLogEntry(entry, witnessed, true))
                assertEquals(entry == TransparencyStatus.Match || entry == TransparencyStatus.Missing,
                    acceptableLogEntry(entry, witnessed, false))
            }
        }
    }

    @Test fun localReadAndKeyBinding() {
        val blank = local.verify(empty)
        assertEquals(0, blank.size)
        assertFalse(blank.witnessed)
        val one = local.verify(first, blank.checkpoint)
        assertEquals(1, one.size)
        assertTrue("Root did not match", one.root == first.note.lines()[2])
        assertEquals(TransparencyStatus.Match, one.status(account, key))
        assertEquals(TransparencyStatus.Match, one.status(account, key + "="))
        assertEquals(TransparencyStatus.Missing, one.status(other, key))
        assertEquals(TransparencyStatus.Mismatch, one.status(account, changed))
        val two = local.verify(second, one.checkpoint)
        assertEquals(TransparencyStatus.Match, two.status(other, changed))
        assertEquals(TransparencyStatus.Match, two.status(account, key))
        val three = local.verify(revoked, two.checkpoint)
        assertEquals(TransparencyStatus.Revoked, three.status(account, key))
        assertEquals(TransparencyStatus.Match, three.status(other, changed))
        assertEquals(TransparencyStatus.Missing, three.status(third, changed))
        val four = local.verify(rotated, three.checkpoint)
        assertEquals(TransparencyStatus.Match, four.status(account, changed))
        assertEquals(TransparencyStatus.Mismatch, four.status(account, key))
    }

    @Test fun comparesVerifiedPeerHeadsAndSavedHistory() {
        val latest = local.verify(revoked, first.note, second.note)
        latest.requireConsistent(second.note)
        latest.requireConsistent(first.note)
        latest.requireConsistent(latest.checkpoint)
        rejects(TransparencyProblem.Fork) { latest.requireConsistent(divergent.note) }
        rejects(TransparencyProblem.Fork) { local.verify(first, divergent.note) }
        rejects(TransparencyProblem.Fork) { local.verify(second, gossip = divergent.note) }
        rejects(TransparencyProblem.Stale) { local.verify(first, previous = revoked.note) }
        rejects(TransparencyProblem.Stale) { local.verify(first, gossip = revoked.note) }
        rejects(TransparencyProblem.Stale) { latest.requireConsistent(rotated.note) }
        // Unsigned or malformed gossip cannot trigger a persistent fork warning.
        rejects(TransparencyProblem.Invalid) { latest.requireConsistent(divergent.note.dropLast(10)) }
        rejects(TransparencyProblem.Invalid) { latest.requireConsistent(first.note.replace("\n1\n", "\n2\n")) }
        rejects(TransparencyProblem.Invalid) { latest.requireConsistent("not a checkpoint") }
    }

    @Test fun accountRevocationNeedsNeitherContactNorCurrentMaster() {
        val saves = mutableListOf<Pair<String, Boolean>>()
        val result = withdrawAccountKey(account, first.note, false, { local.verify(second, it) },
            { local.verify(revoked, it) }) { note, held -> saves.add(note to held) }
        assertEquals(KeyLogWithdrawal.Revoked, result)
        assertEquals(listOf(second.note to false, revoked.note to false), saves)
        for (who in listOf(account, third)) {
            val inactive = withdrawAccountKey(who, null, false, { local.verify(revoked) },
                { error("Do not mutate a missing or withdrawn listing") }) { _, held -> assertFalse(held) }
            assertEquals(KeyLogWithdrawal.Inactive, inactive)
        }
        rejects(TransparencyProblem.Unconfirmed) {
            withdrawAccountKey(other, null, false, { local.verify(second) },
                { local.verify(revoked) }) { _, _ -> }
        }
        rejects(TransparencyProblem.Unsupported) {
            withdrawAccountKey("@owner:other.test", null, false, { error("Wrong owner") },
                { error("Wrong owner") }) { _, _ -> }
        }
    }

    @Test fun accountRevocationPreservesConflictAndDetectsForks() {
        val saves = mutableListOf<Pair<String, Boolean>>()
        val held = withdrawAccountKey(account, first.note, true, { local.verify(second, it) },
            { local.verify(revoked, it) }) { note, conflict -> saves.add(note to conflict) }
        assertEquals(KeyLogWithdrawal.Conflict, held)
        assertEquals(listOf(first.note to true), saves)
        saves.clear()
        rejects(TransparencyProblem.Fork) {
            withdrawAccountKey(account, first.note, false, { local.verify(divergent, it) },
                { error("No withdrawal on an inconsistent read") }) { note, conflict -> saves.add(note to conflict) }
        }
        assertEquals(listOf(first.note to true), saves)
        saves.clear()
        rejects(TransparencyProblem.Fork) {
            withdrawAccountKey(account, null, false, { local.verify(first) },
                { local.verify(divergent, it) }) { note, conflict -> saves.add(note to conflict) }
        }
        assertEquals(listOf(first.note to false, first.note to true), saves)
        saves.clear()
        rejects(TransparencyProblem.Stale) {
            withdrawAccountKey(account, second.note, false, { local.verify(first, it) },
                { error("No withdrawal on rollback") }) { note, conflict -> saves.add(note to conflict) }
        }
        assertTrue(saves.isEmpty())
    }

    @Test fun verifiedWitnessAndFreshness() {
        val verified = publicCheck.verify(signed, first.note, now = time)
        assertTrue(verified.witnessed)
        assertEquals(TransparencyStatus.Match, verified.status(account, key))
        assertFalse(local.verify(signed, now = time).witnessed)
        rejects(TransparencyProblem.Stale) { publicCheck.verify(second, now = time) }
        rejects(TransparencyProblem.Stale) { publicCheck.verify(signed, now = time + 86401) }
        rejects(TransparencyProblem.Stale) { publicCheck.verify(signed, now = time - 301) }
        assertTrue(publicCheck.verify(signed, now = time + 86400).witnessed)
        assertTrue(publicCheck.verify(signed, now = time - 300).witnessed)
        rejects(TransparencyProblem.Stale) { MessengerTransparency(operator, unknown).verify(signed, now = time) }
        rejects(TransparencyProblem.Invalid) {
            val swapped = first.note + signed.note.removePrefix(second.note)
            publicCheck.verify(response(swapped, first.raw), now = time)
        }
        rejects(TransparencyProblem.Invalid) {
            publicCheck.verify(response(signed.note + signed.note.removePrefix(second.note), signed.raw), now = time)
        }
        rejects(TransparencyProblem.Invalid) { MessengerTransparency(operator, operator) }
        rejects(TransparencyProblem.Invalid) { MessengerTransparency(operator, "independent.test/one+f329e156+BKLipfpxikc1JwJo3RY00UZwIA9bUVnLdLjaroLwkEek") }
    }

    @Test fun checksSignaturesEncodingLeafOrderAndTransitions() {
        rejects(TransparencyProblem.Invalid) { local.verify(response(second.note, divergent.raw)) }
        rejects(TransparencyProblem.Invalid) { local.verify(response(first.note, divergent.raw)) }
        rejects(TransparencyProblem.Invalid) { local.verify(response(first.note, first.raw.dropLast(1))) }
        rejects(TransparencyProblem.Invalid) { local.verify(response(first.note, "A".repeat(131073))) }
        rejects(TransparencyProblem.Invalid) { local.verify(response("x".repeat(32769), first.raw)) }
        rejects(TransparencyProblem.Invalid) { local.verify(response(first.note.replace("\n1\n", "\n01\n"), first.raw)) }
        rejects(TransparencyProblem.Invalid) { local.verify(response(first.note.replace("/keys/v1", "/keys/v2"), first.raw)) }
        rejects(TransparencyProblem.Invalid) { local.verify(response(first.note.dropLast(1), first.raw)) }
        rejects(TransparencyProblem.Invalid) { local.verify(response(first.note, first.raw).put("extra", true)) }
        rejects(TransparencyProblem.Invalid) { local.verify(duplicate) }
        rejects(TransparencyProblem.Invalid) { MessengerTransparency(operator.replace("+", "#")) }
    }

    @Test fun acceptsOnlyOpaqueLocalIdsAndValidKeys() {
        val view = local.verify(first)
        rejects(TransparencyProblem.Unsupported) { view.status("@name:messenger.vellivex.com", key) }
        rejects(TransparencyProblem.Unsupported) { view.status(account + ".test", key) }
        rejects(TransparencyProblem.Invalid) { view.status(account, "invalid") }
        rejects(TransparencyProblem.Invalid) { view.status(account, "A".repeat(43)) }
        rejects(TransparencyProblem.Invalid) { view.status(account, key + "==") }
        rejects(TransparencyProblem.Invalid) { local.publish("", account, key) }
        rejects(TransparencyProblem.Invalid) { local.revoke("\n", account) }
        rejects(TransparencyProblem.Unsupported) { local.publish("ignored", "@other:example.test", key) }
        assertFalse(view.toString().contains(view.root))
    }
}
