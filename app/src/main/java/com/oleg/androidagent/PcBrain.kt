package com.oleg.androidagent

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.time.LocalDate

/** The pairing token authorizes this private PC, never a paid inference API. */
class PcBrain(private val config: JSONObject, httpClient: OkHttpClient, private val store: StateStore? = null) {
    /** With a store (the running agent) a dead tunnel address is replaced by the one pinned in Telegram and the same request is retried once. */
    private val client: OkHttpClient = if (store == null) httpClient else {
        val token = config.optString("bot_token")
        if (token.isBlank()) httpClient else httpClient.newBuilder().addInterceptor(PcUrlInterceptor(config, PcUrlRecovery(config, store, { chat -> TelegramApi(token, httpClient).chat(chat) }))).build()
    }
    private fun scope(): String {
        val identity = config.optString("pc_pairing") + ":" + config.optString("bot_token") + ":" + config.optString("chat_id")
        return java.security.MessageDigest.getInstance("SHA-256").digest(identity.toByteArray()).joinToString("") { "%02x".format(it) }.take(16)
    }
    private fun plans() = PhonePlanQueue(requireNotNull(store), scope())
    internal fun acceptedMessages() = AcceptedPcMessages(requireNotNull(store), scope())
    private fun pendingJobs() = PendingPcJobs(requireNotNull(store), scope())
    fun hasPendingPhone() = store != null && (phoneRunner { error("Read only") }.shouldResume() || pendingJobs().rows().isNotEmpty() || (config.optBoolean("pc_execute_on_phone") && plans().pending()))
    fun dropUnfinished() { if (store != null) phoneRunner { error("Read only") }.abandonPending() }
    /** A pressed button must survive a crash: a meal press is replayed as a message, «Доделать» as a request to resume the stored remainder. */
    fun keepPress(pressed: JSONObject, nextOffset: Long) {
        if (MealBatch.eligible(pressed)) acceptedMessages().accept(listOf(pressed), nextOffset)
        else phoneRunner { error("Read only") }.requestResume()
    }
    fun finishUnfinished(ready: () -> Boolean, stage: () -> String, session: (() -> JSONObject) -> JSONObject, execute: (JSONObject) -> JSONObject): Rendered {
        val runner = phoneRunner(stage, execute)
        if (runner.pending() == null) return Rendered("Нет незавершённого приёма пищи.", false)
        if (!ready()) {
            runner.requestResume()
            return Rendered("Разблокируй телефон. Доделаю сохранённый остаток автоматически, повторно нажимать не нужно.", false)
        }
        val result = session { requireNotNull(runner.resume(true)) }
        return Rendered(receipt(result), false, result.optBoolean("phone_pending"))
    }
    fun resolveFood(item: JSONObject, rows: List<FatUi.Row>, saved: Boolean): Int? {
        require(rows.size in 1..80)
        val body = JSONObject().put("intent", item).put("saved", saved).put("candidates", org.json.JSONArray(rows.map {
            JSONObject().put("name", it.name).put("detail", it.detail)
        }))
        val request = jobRequest("v1/resolve-food").post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType())).build()
        val resolver = client.newBuilder().callTimeout(35, java.util.concurrent.TimeUnit.SECONDS).build()
        val index = JSONObject(Http.text(resolver, request, 2000)).getInt("index")
        require(index == -1 || index in rows.indices)
        return index.takeIf { it >= 0 }
    }
    /** Best effort: sends buffered phone events to the PC (`POST /v1/events`). False keeps them for a later attempt. */
    fun sendEvents(body: JSONObject): Boolean {
        if (!config.optBoolean("pc_consent")) return false
        return try {
            val request = jobRequest("v1/events").post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType())).build()
            JSONObject(Http.text(client.newBuilder().callTimeout(8, java.util.concurrent.TimeUnit.SECONDS).build(), request, 2000)).optInt("accepted", -1) >= 0
        } catch (e: ApiFailure) { e.status == 400 /* a batch the PC calls malformed would block the queue for ever */ }
        catch (_: Exception) { false }
    }
    /** A rendered receipt; [confirm] = the PC reopened the meal as a draft, so the message carries the "Записать" button. */
    data class Rendered(val text: String, val confirm: Boolean, val finish: Boolean = false)
    private fun drainPhoneRendered(ready: () -> Boolean, stage: () -> String, session: (() -> JSONObject) -> JSONObject = { it() }, execute: (JSONObject) -> JSONObject): List<Rendered> =
        plans().drain(ready) { id, prepared -> if (!MealDates.allowed(prepared.getJSONObject("plan").getString("date"))) phoneRunner(stage, execute).cancel(id, prepared) else session { phoneRunner(stage, execute).run(id, prepared) } }.map { Rendered(receipt(it), retryable(it), it.optBoolean("phone_pending")) }
    fun resumePhoneRendered(ready: () -> Boolean, stage: () -> String, session: (() -> JSONObject) -> JSONObject = { it() }, execute: (JSONObject) -> JSONObject): List<Rendered> {
        val replies = mutableListOf<Rendered>()
        if (pendingJobs().rows().isEmpty() && !plans().pending() && phoneRunner(stage, execute).shouldResume() && ready()) session { phoneRunner(stage, execute).resume() ?: JSONObject() }.takeIf { it.has("status") }?.let {
            replies.add(Rendered(receipt(it), false, it.optBoolean("phone_pending")))
        }
        for (row in pendingJobs().rows()) {
            val id = row.getString("id")
            val cancelled = row.optBoolean("cancel")
            lastConfirm = false
            lastFinish = false
            try {
                val text = if (!MealDates.allowed(row.getString("date"))) "Ожидание ответа ПК истекло. Проверь дневник и пришли еду заново, если она не записана."
                else {
                    // Short timeout: this runs between Telegram polls, so a silent PC must not delay the next meal.
                    val result = try { JSONObject(Http.text(client.newBuilder().callTimeout(10, java.util.concurrent.TimeUnit.SECONDS).build(), jobRequest("v1/jobs/$id").get().build(), 16000)) }
                    catch (error: java.io.IOException) {
                        if ((error as? ApiFailure)?.status == 404) {
                            replies.add(Rendered(if (cancelled) "Запрос отменён: ПК его не получил." else "ПК не получил запрос. Пришли еду заново.", false))
                            pendingJobs().remove(id)
                        }
                        continue
                    }
                    if (result.optString("status") in setOf("queued", "running")) continue
                    if (cancelled && result.optString("status") == "prepared" && row.getBoolean("phone")) {
                        receipt(phoneRunner(stage, execute).cancel(id, result))
                    } else if (cancelled && result.optString("status") == "failed" && result.optBoolean("confirm")) {
                        // A newer request owns the PC draft, so only the latest one is closed there.
                        if (id == store?.get("pc_last_job")) cancelDraft()
                        "Запрос отменён. Эта еда не записана."
                    } else finish(id, row.getBoolean("phone"), result, ready, stage, session, execute)
                }
                replies.add(Rendered(text, lastConfirm, lastFinish))
                pendingJobs().remove(id)
            } catch (error: InterruptedException) {
                throw error
            } catch (error: Exception) {
                // One unusable answer must not stop other rows or the queue. Retried quietly until the date changes;
                // a plan that already reached the queue belongs to the queue.
                Telemetry.log("pc_call", Telemetry.requestHash(id), false, errClass = Telemetry.errClass(error), flags = mapOf("call" to "resume"))
                if (plans().contains(id)) pendingJobs().remove(id)
            }
        }
        if (config.optBoolean("pc_execute_on_phone")) replies.addAll(drainPhoneRendered(ready, stage, session, execute))
        return replies
    }
    fun resumePhone(ready: () -> Boolean, stage: () -> String, session: (() -> JSONObject) -> JSONObject = { it() }, execute: (JSONObject) -> JSONObject): List<String> =
        resumePhoneRendered(ready, stage, session, execute).map { it.text }
    /** Best effort: a cancelled estimated draft must not be confirmable by a later "ок". Never breaks the local cancel. */
    fun cancelDraft() {
        try {
            val request = jobRequest("v1/drafts/cancel").post("{}".toRequestBody("application/json; charset=utf-8".toMediaType())).build()
            Http.text(client.newBuilder().callTimeout(5, java.util.concurrent.TimeUnit.SECONDS).build(), request, 2000)
        } catch (_: java.io.IOException) {
        } catch (_: IllegalArgumentException) {
        }
    }
    fun cancelPendingPhone(): List<String> {
        dropUnfinished()
        pendingJobs().cancelAll()
        return plans().drain({ true }) { id, prepared -> phoneRunner { error("Cancel never executes") }.cancel(id, prepared) }.map(::receipt).ifEmpty { listOf("Отмена принята. Результат уже запущенного запроса проверю отдельно.") }
    }
    data class Health(val limited: Boolean, val reset: String, val phone: Boolean = false)
    fun check(): Health {
        val endpoint = endpoint(config.optString("pc_url"))
        val token = config.optString("pc_pairing")
        require(token.matches(Regex("[A-Za-z0-9_-]{32,200}"))) { "Введи код сопряжения из помощника на ПК." }
        val request = Request.Builder().url(endpoint.newBuilder().addPathSegment("health").build())
            .header("Authorization", "Bearer $token").get().build()
        val checker = client.newBuilder().callTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(10, java.util.concurrent.TimeUnit.SECONDS).build()
        val json = try { JSONObject(Http.text(checker, request, 4000)) }
        catch (e: ApiFailure) {
            throw IllegalArgumentException(if (e.status == 401) "ПК не принял код сопряжения." else "ПК недоступен. Проверь помощник и HTTPS-адрес.")
        }
        require(json.optString("status") == "ready" && json.optString("provider") == "claude-subscription") { "По этому адресу не найден помощник Android Agent." }
        val reset = json.optString("reset").takeIf { it.matches(Regex("(?:[01][0-9]|2[0-3]):[0-5][0-9]")) }.orEmpty()
        val targets = json.optJSONArray("execution_targets")
        val phone = targets != null && (0 until targets.length()).any { targets.optString(it) == "phone" }
        return Health(json.optBoolean("subscription_limited"), reset, phone)
    }
    fun parse(text: String, photo: ByteArray? = null, voice: ByteArray? = null): JSONObject {
        require(config.optBoolean("pc_consent")) { "Включи ИИ по подписке на вкладке ИИ. Сообщение будет отправлено на твой ПК и в Claude." }
        require(text.length in 1..4000) { "Пришли текст еды длиной до 4000 символов." }
        val endpoint = endpoint(config.optString("pc_url"))
        val token = config.optString("pc_pairing")
        require(token.matches(Regex("[A-Za-z0-9_-]{32,200}"))) { "Подключи ПК в разделе ИИ. API-ключ не нужен." }
        require(photo == null || voice == null)
        val payload = JSONObject().put("text", text).put("date", LocalDate.now().toString())
        val conversation = store?.get("pc_dialogue").orEmpty()
        if (conversation.matches(Regex("[a-f0-9-]{36}"))) payload.put("conversation", conversation)
        if (photo != null) {
            require(photo.size in 1..4_000_000)
            val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeByteArray(photo, 0, photo.size, bounds)
            require(bounds.outWidth in 1..4096 && bounds.outHeight in 1..4096) { "Фотография слишком большая или повреждена. Пришли её как фото в Telegram." }
            val mime = if (photo.size >= 3 && photo[0] == 0xff.toByte() && photo[1] == 0xd8.toByte()) "image/jpeg" else "image/png"
            payload.put("image", JSONObject().put("media_type", mime).put("data", android.util.Base64.encodeToString(photo, android.util.Base64.NO_WRAP)))
        }
        if (voice != null) {
            require(voice.size in 1..4_000_000)
            payload.put("voice", JSONObject().put("data", android.util.Base64.encodeToString(voice, android.util.Base64.NO_WRAP)))
        }
        val request = Request.Builder().url(endpoint.newBuilder().addPathSegments("v1/meal").build())
            .header("Authorization", "Bearer $token")
            .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        val response = try { JSONObject(Http.text(client, request, 16000)) }
        catch (e: ApiFailure) {
            throw IllegalArgumentException(when(e.status) {
                401 -> "ПК не принял код сопряжения. Проверь подключение в разделе ИИ."
                429 -> if (e.reason == "subscription_limit") "Достигнут лимит подписки Claude." +
                    (if (e.resetHint.isNotBlank()) " Сброс в ${e.resetHint} по времени ПК." else "") +
                    " Платный API не подключался. Пока можно использовать /meal."
                    else "ПК занят предыдущим запросом. Подожди и отправь сообщение заново."
                410 -> {
                    store?.put("pc_dialogue", "")
                    "Контекст уточнения истёк или ПК перезапустился. Пришли описание еды или фото заново."
                }
                503, 504 -> "Подписка на ПК сейчас недоступна или исчерпан лимит. Платный API не подключался. Можно использовать /meal."
                else -> "Не удалось связаться с ПК. Проверь, что ПК и помощник включены. Можно использовать /meal."
            })
        }
        val nextConversation = response.optString("conversation")
        store?.put("pc_dialogue", if (nextConversation.matches(Regex("[a-f0-9-]{36}"))) nextConversation else "")
        require(response.optString("question").isBlank()) {
            (response.optString("transcript").takeIf { it.isNotBlank() }?.let { "Распознал: ${it.take(400)}\n" }.orEmpty()) + response.optString("question").take(500)
        }
        return Meals.validate(response)
    }
    private fun jobRequest(path: String, settings: JSONObject = config): Request.Builder {
        require(settings.optBoolean("pc_consent")) { "Подключи помощник ПК на вкладке ИИ. Он распознаёт еду, запись выполняется на выбранном устройстве." }
        val token = settings.optString("pc_pairing")
        require(token.matches(Regex("[A-Za-z0-9_-]{32,200}"))) { "Сохрани код сопряжения ПК на вкладке ИИ." }
        return Request.Builder().url(endpoint(settings.optString("pc_url")).newBuilder().addPathSegments(path).build())
            .header("Authorization", "Bearer $token")
    }
    /** True when the last PC result is an estimated meal shown for confirmation; the reply then gets the "Записать" button. */
    @Volatile var lastFinish = false
        private set
    @Volatile var lastConfirm = false
        private set
    /** Progress texts of the poll loop (one attempt per [POLL_MILLIS]); neutral, since the request may be a correction or a question. */
    object Progress {
        const val POLL_MILLIS = 3000L
        const val THINKING = "Думаю…"
        const val STILL = "Всё ещё считаю, отвечу здесь."
        fun message(attempt: Int): String? = when {
            attempt == 1 -> THINKING                       // ~6 s after the job was accepted
            attempt >= 20 && attempt % 20 == 0 -> STILL    // then at most every ~60 s
            else -> null
        }
    }
    /** Read-only: the usual PC address recovery applies, nothing is executed. */
    fun look(body: JSONObject): JSONObject {
        val bounded = client.newBuilder().retryOnConnectionFailure(false)
            .followRedirects(false).followSslRedirects(false)
            .callTimeout(75, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(70, java.util.concurrent.TimeUnit.SECONDS).build()
        val request = jobRequest("v1/agent/look")
            .post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType())).build()
        return JSONObject(Http.text(bounded, request, 16000))
    }

    internal fun observeTransport(settings: () -> JSONObject = { config }): ObserveTransport {
        val bounded = client.newBuilder().retryOnConnectionFailure(false)
            .followRedirects(false).followSslRedirects(false)
            .callTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(28, java.util.concurrent.TimeUnit.SECONDS).build()
        return object : ObserveTransport {
            @Volatile private var call: okhttp3.Call? = null
            @Volatile private var stopped = false
            private fun send(request: Request): JSONObject? {
                if (stopped) throw java.io.IOException("stopped")
                val active = bounded.newCall(request)
                call = active
                if (stopped) active.cancel()
                try {
                    active.execute().use { response ->
                        if (response.code == 409) return null
                        if (!response.isSuccessful) throw ApiFailure(response.code)
                        val source = requireNotNull(response.body).source()
                        if (source.request(190001)) throw java.io.IOException("command_response_too_large")
                        return JSONObject(source.readUtf8())
                    }
                } finally { call = null }
            }
            override fun next(): JSONObject? = send(jobRequest("v1/commands/next", settings()).get().build())?.optJSONObject("command")
            override fun result(body: JSONObject): Boolean = send(jobRequest("v1/commands/result", settings())
                .post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType())).build()) != null
            override fun cancel() { stopped = true; call?.cancel() }
        }
    }

    fun evidence(job: String, stage: String, error: Exception, screen: JSONObject) {
        val body = JSONObject().put("job", job).put("stage", stage.substringBefore(' ').take(64).ifBlank { "meal" })
            .put("error", (error.message ?: error.javaClass.simpleName).take(700)).put("screen", screen)
        if (error is DiaryVerificationFailure) body.put("diary", error.diary)
        Thread({
            try {
                val request = jobRequest("v1/agent/evidence").post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType())).build()
                Http.text(client.newBuilder().callTimeout(3, java.util.concurrent.TimeUnit.SECONDS).retryOnConnectionFailure(false).build(), request, 2000)
            } catch (_: Exception) { /* Evidence must never change a meal result. */ }
        }, "meal-evidence").apply { isDaemon = true }.start()
    }

    fun submit(messages: List<JSONObject>, telegram: TelegramApi, phoneStage: () -> String = { "" }, progress: (String) -> Unit = {}, phoneReady: () -> Boolean = { true }, phoneSession: (() -> JSONObject) -> JSONObject = { it() }, executeOnPhone: ((JSONObject) -> JSONObject)? = null): String {
        require(messages.size in 1..12)
        val payload = JSONObject().put("date", LocalDate.now().toString())
        val descriptions = messages.map { it.optString("text", it.optString("caption")) }.filter { it.isNotBlank() }
        val description = descriptions.joinToString("\n").ifBlank { "Разбери присланные фото еды, этикеток или штрихкодов. Запиши свою еду в дневник." }
        require(description.length <= 4000) { "Описание еды слишком длинное." }
        payload.put("text", description)
        val photos = org.json.JSONArray()
        var voices = 0
        var photoBytes = 0L
        for (message in messages) {
            if (message.has("photo")) {
                val photo = message.objects("photo").filter { it.optLong("file_size") in 1..4_000_000 }.lastOrNull()
                require(photo != null && photos.length() < 10) { "Пришли до 10 фото по 4 МБ в одном запросе." }
                photoBytes += photo.optLong("file_size")
                require(photoBytes <= 16_000_000) { "Фото в одном запросе вместе больше 16 МБ. Пришли меньше фото." }
                val bytes = telegram.download(photo.getString("file_id"), photo.optLong("file_size"), 4_000_000)
                photos.put(JSONObject().put("media_type", "image/jpeg").put("data", android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)))
            }
            if (message.has("voice")) {
                val voice = message.getJSONObject("voice")
                require(++voices == 1 && voice.optInt("duration") in 1..120) { "Один голосовой комментарий до 120 секунд на запрос." }
                val bytes = telegram.download(voice.getString("file_id"), voice.optLong("file_size"), 4_000_000)
                payload.put("voice", JSONObject().put("data", android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)))
            }
        }
        payload.put("images", photos)
        payload.put("capabilities", org.json.JSONArray().put("rich_table").put("past_dates"))
        val phone = config.optBoolean("pc_execute_on_phone")
        if (phone) {
            requireNotNull(executeOnPhone) { "Исполнитель на телефоне не готов." }
            require(check().phone) { "Помощник ПК пока не поддерживает запись на телефоне. Обнови помощник; в эмулятор ничего не отправляю." }
            payload.put("target", "phone")
        }
        val identity = config.optString("bot_token") + ":" + config.optString("chat_id") + ":" + messages.joinToString(",") { it.getLong("message_id").toString() }
        val id = java.security.MessageDigest.getInstance("SHA-256").digest(identity.toByteArray()).joinToString("") { "%02x".format(it) }
        payload.put("request_id", id)
        val request = jobRequest("v1/log").post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType())).build()
        store?.put("pc_last_job", id)
        store?.let {
            pendingJobs().add(id, phone)
            acceptedMessages().remove(messages.first().getLong("message_id"))
        }
        lastConfirm = false
        fun complete(result: JSONObject): String {
            val text = finish(id, phone, result, phoneReady, phoneStage, phoneSession, executeOnPhone)
            store?.let { pendingJobs().remove(id) }
            return text
        }
        val callStarted = System.nanoTime()
        val response = try { JSONObject(Http.text(client, request, 16000)) }
        catch (error: java.io.IOException) {
            Telemetry.log("pc_call", Telemetry.requestHash(id), false, (System.nanoTime() - callStarted) / 1_000_000, Telemetry.errClass(error), flags = mapOf("call" to "log"))
            if (error is ApiFailure && error.status in 400..499) {
                store?.let { pendingJobs().remove(id) }
                if (error.status == 409) return "Запрос с этими сообщениями уже существует с другими данными или датой. Проверь /status и пришли новое сообщение."
                throw error
            }
            return DELAYED
        }
        Telemetry.log("pc_call", Telemetry.requestHash(id), true, (System.nanoTime() - callStarted) / 1_000_000, flags = mapOf("call" to "log"))
        if (response.optString("status") !in setOf("queued", "running")) return complete(response)
        var failures = 0
        for (attempt in 0 until 200) {
            Thread.sleep(Progress.POLL_MILLIS)
            val result = try { JSONObject(Http.text(client, jobRequest("v1/jobs/$id").get().build(), 16000)) }
            catch (error: java.io.IOException) {
                Telemetry.log("pc_call", Telemetry.requestHash(id), false, errClass = Telemetry.errClass(error), flags = mapOf("call" to "poll"))
                if (++failures >= 3) return DELAYED
                continue
            }
            failures = 0
            if (result.optString("status") !in setOf("queued", "running")) return complete(result)
            Progress.message(attempt)?.let(progress)
        }
        return DELAYED
    }
    private fun finish(id: String, phone: Boolean, result: JSONObject, phoneReady: () -> Boolean, phoneStage: () -> String, phoneSession: (() -> JSONObject) -> JSONObject, executeOnPhone: ((JSONObject) -> JSONObject)?): String {
        lastConfirm = result.optString("status") == "failed" && result.optBoolean("confirm")
        if (lastConfirm) {
            dropUnfinished()
            MealTable.draft(result)?.let { return it }
        }
        if (phone && result.optString("status") in setOf("prepared", "complete", "executing")) {
            require(result.optString("target") == "phone") { "ПК вернул результат другого исполнителя. Автоматически на эмулятор не переключаюсь." }
        }
        return if (result.optString("status") == "prepared" && phone) {
            phoneRunner(phoneStage, requireNotNull(executeOnPhone)).status(id)?.let { return receipt(it) }
            dropUnfinished()
            plans().add(id, result)
            val completed = drainPhoneRendered(phoneReady, phoneStage, phoneSession, requireNotNull(executeOnPhone)).map { it.text }
            val pending = if (plans().contains(id)) "ИИ распознал еду. План сохранён в очередь. Можно выключить экран. Запишу автоматически после разблокировки телефона; повторно отправлять еду не нужно."
            else ""
            MealTable.join(completed + listOf(pending).filter { it.isNotBlank() })
        } else receipt(result)
    }
    fun jobStatus(): String {
        val id = store?.get("pc_last_job").orEmpty()
        if (!id.matches(Regex("[a-f0-9]{64}"))) return "Помощник ПК подключён. Опиши еду или пришли фото с голосом."
        if (plans().contains(id)) return "Еда распознана и ждёт готовности телефона: включённого экрана, снятой блокировки и подключённой службы управления Android Agent. Повторно отправлять не нужно."
        phoneRunner { throw IllegalStateException("Status never writes") }.status(id)?.let { return lastRequest(receipt(it, offerRetry = false)) }
        return lastRequest(receipt(JSONObject(Http.text(client, jobRequest("v1/jobs/$id").get().build(), 16000)), offerRetry = false))
    }
    private fun lastRequest(text: String) = if (MealTable.isMarked(text)) MealTable.join(listOf("Последний запрос:", text)) else "Последний запрос:\n$text"
    private fun phoneRunner(stage: () -> String = { "" }, execute: (JSONObject) -> JSONObject) = PhoneMealRunner(requireNotNull(store), object : PhoneMealRunner.Remote {
        private fun post(id: String, action: String, body: JSONObject): JSONObject = JSONObject(Http.text(client.newBuilder().callTimeout(10, java.util.concurrent.TimeUnit.SECONDS).build(),
            jobRequest("v1/jobs/$id/$action").post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType())).build(), 16000))
        override fun claim(id: String) = post(id, "claim", JSONObject())
        override fun claim(id: String, token: String) = post(id, "claim", JSONObject().put("claim_token", token))
        override fun report(id: String, result: JSONObject): JSONObject {
            // table/meal are phone-side presentation only; the PC receipt schema does not carry them.
            val wire = JSONObject(result.toString()).apply { remove("table"); remove("meal") }
            return post(id, "receipt", wire).also { if (it.optString("status") != "accepted") throw java.io.IOException("ПК не подтвердил квитанцию телефона.") }
        }
    }, stage, version = store?.get("app_version_code")?.toIntOrNull() ?: 29, scope = scope(), execute = execute)
    /** Nothing was saved and the PC reopened the meal as a draft (the PC does so on the same receipt), so the owner may press ✅. */
    private fun retryable(result: JSONObject) = result.optString("status") == "failed" && !result.optBoolean("phone_pending") &&
        !result.optBoolean("unreported") && !result.has("not_restored") && result.optString("stage") in PRE_COMMIT_STAGES && result.optJSONArray("receipts")?.length().let { it == null || it == 0 }
    internal fun receipt(result: JSONObject, offerRetry: Boolean = true): String {
        lastFinish = offerRetry && result.optBoolean("phone_pending")
        if (result.optBoolean("phone_pending")) {
            lastConfirm = false
            val saved = result.objects("receipts").joinToString("\n") { it.optString("preview") }
            return (if (saved.isNotBlank()) "Уже записано и проверено:\n$saved\n\n" else "") +
                result.optString("message") + "\nОстаток сохранён на телефоне. " + if (offerRetry) "Нажми «Доделать»." else "Повторно отправлять еду не нужно."
        }
        if (offerRetry && result.optString("status") == "failed" && result.has("not_restored") && result.optString("stage") in PRE_COMMIT_STAGES) {
            // The PC kept another open draft untouched; a ✅ would confirm that one, so no button.
            val reason = result.optString("message", "ничего не записано").trim().trimEnd('.')
            return "Не записалось: $reason. " + if (result.optString("not_restored") == "busy") BUSY_FOOTER else "Напиши «повтори ...», если нужно."
        }
        if (offerRetry && retryable(result)) {
            lastConfirm = true
            val message = result.optString("message", "Не записалось.").trim()
            result.optJSONObject("table")?.let { table ->
                return MealTable.mark(MealTable.html(table, "${MealTable.mealName(result.optString("meal"))} — не записалось", message, RETRY_FOOTER))
            }
            return "$message\n\n$RETRY_FOOTER"
        }
        val savedBeforeFailure = result.objects("receipts").takeIf { it.isNotEmpty() }?.let { rows ->
            "До остановки уже сохранено и проверено:\n" + rows.joinToString("\n") { it.optString("preview") } + "\n\n"
        }.orEmpty()
        return when (result.optString("status")) {
            "queued", "running" -> "Запрос обрабатывается на ПК. Повторять еду не нужно."
            "claiming" -> result.optString("message")
            "prepared" -> "ПК распознал еду. Запись на телефоне ещё не началась. Автоматически из /status её не запускаю."
            "executing" -> "Запись выполняется на телефоне. Не отправляй еду повторно."
            "complete" -> MealTable.receipt(result) ?: ("Еда сохранена и проверена в твоём FatSecret:\n" +
                result.objects("receipts").joinToString("\n\n") { it.optString("preview") + if (it.optString("source") == "estimate") "\nКБЖУ и/или вес оценены по фото/описанию." else "" } +
                result.optString("notes").takeIf { it.isNotBlank() }?.let { "\n\n$it" }.orEmpty() +
                result.optJSONArray("sources")?.let { values -> (0 until values.length()).joinToString("\n", "\n") { values.getString(it) } }.orEmpty())
            "failed" -> savedBeforeFailure + result.optString("message", "Запрос не выполнен. Ничего нового не записано.")
            else -> savedBeforeFailure + result.optString("message", "Результат неизвестен. Проверь дневник; повторять запись автоматически нельзя.")
        }
    }
    companion object {
        private const val DELAYED = "Ответ ПК задерживается. Запрос сохранён; проверю результат автоматически. Повторно отправлять еду не нужно."
        val PRE_COMMIT_STAGES = setOf("open_screen", "before_commit")
        const val BUSY_FOOTER = "Сейчас у тебя другой черновик, закончи его или напиши «повтори ...»."
        const val RETRY_FOOTER = "Нажми ✅ Записать, чтобы повторить."
        fun endpoint(value: String): okhttp3.HttpUrl {
            val url = try { value.trim().toHttpUrl() } catch (_: IllegalArgumentException) {
                throw IllegalArgumentException("Укажи HTTPS-адрес своего ПК.")
            }
            require(url.isHttps && url.username.isBlank() && url.password.isBlank() && url.query == null && url.fragment == null && url.encodedPath == "/") {
                "Нужен HTTPS-адрес ПК без пути, логина и параметров."
            }
            return url
        }
    }
}
