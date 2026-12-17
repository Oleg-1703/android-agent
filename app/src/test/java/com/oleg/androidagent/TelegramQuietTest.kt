package com.oleg.androidagent

import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class TelegramQuietTest {
    private val requests = mutableListOf<Pair<String, Map<String, String>>>()
    private fun api(failEdit: Boolean = false, offline: Boolean = false): TelegramApi {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val body = request.body as FormBody
            val method = request.url.pathSegments.last()
            requests.add(method to (0 until body.size).associate { body.name(it) to body.value(it) })
            if (offline) throw java.io.IOException("offline")
            val json = if (failEdit && method == "editMessageText") """{"ok":false,"error_code":400}"""
                else """{"ok":true,"result":{"message_id":${requests.size}}}"""
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(json.toResponseBody()).build()
        }.build()
        return TelegramApi("123456:" + "x".repeat(30), client)
    }

    @Test fun progressAndExplicitSilentSendDisableNotifications() {
        val api = api()
        api.progress(1, "Думаю…")
        api.send(1, "Принял фото", silent = true)
        assertTrue(requests.all { it.second["disable_notification"] == "true" })
    }

    @Test fun stagesAndMultipleCardsEditOneMessage() {
        val progress = api().progressMessage(1)
        listOf("Разобрал", "Прочитан", "Проверяю", "Вторая карточка").forEach(progress)
        assertEquals(listOf("sendMessage", "editMessageText", "editMessageText", "editMessageText"), requests.map { it.first })
        assertTrue(requests.drop(1).all { it.second["message_id"] == "1" })
    }

    @Test fun editFailureFallsBackToSilentSendAndUsesNewId() {
        val progress = api(failEdit = true).progressMessage(1)
        progress("Первый"); progress("Второй"); progress("Третий")
        assertEquals(listOf("sendMessage", "editMessageText", "sendMessage", "editMessageText", "sendMessage"), requests.map { it.first })
        assertEquals("3", requests[3].second["message_id"])
        assertTrue(requests.filter { it.first == "sendMessage" }.all { it.second["disable_notification"] == "true" })
    }

    @Test fun failedProgressDeliveryDoesNotInterruptExecution() {
        api(offline = true).progressMessage(1)("Проверяю")
    }

    @Test fun failureReceiptAndDraftRemainLoudAfterProgress() {
        val api = api()
        api.progressMessage(1)("Проверяю")
        api.send(1, "Не удалось записать вторую карточку")
        api.send(1, "Записано: первая карточка")
        api.send(1, "Расчёт", confirm = true, parseMode = "HTML")
        assertTrue(requests.drop(1).all { it.second["disable_notification"] != "true" })
        assertTrue(requests.last().second.getValue("reply_markup").contains("meal:confirm"))
    }
}
