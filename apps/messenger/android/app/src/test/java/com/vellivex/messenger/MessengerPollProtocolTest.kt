package com.vellivex.messenger

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MessengerPollProtocolTest {
    @Test fun forgedVoterFieldsAndMalformedStartsNeverProduceBallots() {
        val vote = MessengerPollVote("\$event", listOf(0)).toVoteContent()
        vote.getJSONObject(POLL_FIELD).put("sender", "@someone:fixture")
        assertNull(readPollVote(vote))
        val created = newMessengerPoll("Question", listOf("Yes", "No"), false)!!.toStartContent()
        created.getJSONObject(POLL_FIELD).put("target", "\$different")
        assertNull(readPollStart(created))
    }

    @Test fun roundTripsAndRejectsEditsAndMalformedFields() {
        val poll = newMessengerPoll("Meeting?", listOf("Morning", "Evening"), true)!!
        val vote = MessengerPollVote("\$room-event", listOf(1))
        val creation = poll.toStartContent()
        val ballot = vote.toVoteContent()
        assertFalse(ballot.has("m.relates_to"))
        assertEquals(poll, readPollStart(JSONObject(creation.toString())))
        assertEquals(vote, readPollVote(JSONObject(ballot.toString())))
        assertNotNull(readPollVote(MessengerPollVote(vote.target, emptyList()).toVoteContent()))
        assertNull(readPollVote(ballot.put("m.relates_to", JSONObject())))
        assertNull(readPollStart(creation.put("m.new_content", JSONObject())))
        assertNull(readPollStart(JSONObject().put("msgtype", "m.text").put("body", POLL_START_BODY)))
        for (invalid in listOf(JSONArray().put("1"), JSONArray().put(-1), JSONArray().put(0).put(0))) {
            val content = vote.toVoteContent()
            content.getJSONObject("com.vellivex.poll.v1").put("choices", invalid)
            assertNull(readPollVote(content))
        }
    }
}
