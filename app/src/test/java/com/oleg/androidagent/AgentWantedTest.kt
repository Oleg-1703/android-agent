package com.oleg.androidagent

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AgentWantedTest {
    private class Memory : StateStore {
        val values = mutableMapOf<String, String>()
        override fun get(key: String) = values[key].orEmpty()
        override fun put(key: String, value: String) { values[key] = value }
    }
    private fun config() = JSONObject().put("bot_token", "123:" + "a".repeat(25)).put("chat_id", "7")

    @Test fun upgradeNeedsCompleteValidTelegramConfig() {
        val wanted = AgentWanted(Memory())
        assertTrue(wanted.wanted(config()))
        assertFalse(wanted.wanted(JSONObject()))
        assertFalse(wanted.wanted(config().put("bot_token", "bad")))
        for (owner in listOf("0", "-7", "bad")) assertFalse(wanted.wanted(config().put("chat_id", owner)))
    }
    @Test fun explicitStopOverridesUpgradeAndSurvivesRecreation() {
        val store = Memory()
        AgentWanted(store).set(false)
        assertFalse(AgentWanted(store).wanted(config()))
        AgentWanted(store).set(true)
        assertTrue(AgentWanted(store).wanted(config()))
        AgentWanted(store).set(false)
        assertFalse(AgentWanted(store).wanted(config()))
    }
    @Test fun unknownStoredValueFailsClosed() {
        val store = Memory()
        store.put("agent_wanted", "broken")
        assertFalse(AgentWanted(store).wanted(config()))
    }
}
