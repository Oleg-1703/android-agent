package com.oleg.androidagent

import org.json.JSONObject

class AgentWanted(private val store: StateStore) {
    fun wanted(config: JSONObject): Boolean = when (store.get("agent_wanted")) {
        "true" -> true
        "" -> validConfig(config)
        else -> false
    }
    fun set(wanted: Boolean) = store.put("agent_wanted", wanted.toString())

    companion object {
        fun validConfig(config: JSONObject): Boolean =
            config.optString("bot_token").matches(Regex("[0-9]+:[A-Za-z0-9_-]{20,}")) &&
                config.optString("chat_id").toLongOrNull()?.let { it > 0 } == true
    }
}
