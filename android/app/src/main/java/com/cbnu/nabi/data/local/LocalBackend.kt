package com.cbnu.nabi.data.local

import android.content.Context
import com.cbnu.nabi.ui.ProfileStore
import org.json.JSONArray
import org.json.JSONObject
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** An error shaped like the backend's `{"error": {"code", "message"}}` envelope. */
class LocalError(val status: Int, val code: String, message: String) : Exception(message) {
    fun body(): String = JSONObject().put("error", JSONObject().put("code", code).put("message", message)).toString()
}

/**
 * Answers the backend's `/api/v1` routes on the phone, with the same JSON shapes, so
 * [com.cbnu.nabi.data.ApiClient] can fall back to it transparently when the server is down.
 * Only the routes the app calls are implemented.
 */
class LocalBackend(context: Context) {

    private val app = context.applicationContext
    private val store = LocalStore(app)
    private val iso = DateTimeFormatter.ISO_OFFSET_DATE_TIME

    private fun en() = app.resources.configuration.locales[0].language == "en"

    /** Handles one request; [email] is the logged-in user (null for auth routes). */
    fun handle(method: String, pathAndQuery: String, body: JSONObject?, email: String?): String {
        val path = pathAndQuery.substringBefore('?')
        val q = query(pathAndQuery)
        if (method == "GET" && path == "/health") return health().toString()
        if (method == "POST" && path == "/auth/register") return register(body!!).toString()
        if (method == "POST" && path == "/auth/login") return login(body!!).toString()
        val user = email ?: throw LocalError(401, "UNAUTHORIZED", "Not logged in")
        return when {
            method == "GET" && path == "/users/me/state" -> userState(user)
            method == "GET" && path == "/cat/state" -> catState(user)
            method == "GET" && path == "/missions/active" -> activeMissions(user)
            method == "POST" && path.startsWith("/missions/") && path.endsWith("/complete") ->
                completeMission(user, path.removePrefix("/missions/").removeSuffix("/complete").toInt())
            method == "POST" && path == "/chat/messages" -> chat(user, body!!)
            method == "GET" && path == "/chat/history" -> chatHistory(user, q["limit"]?.toIntOrNull() ?: 50)
            method == "POST" && path == "/sleep-records" -> createSleep(user, body!!, upsert = false)
            method == "POST" && path == "/behavior-records" -> createBehavior(user, body!!, upsert = false)
            method == "GET" && path == "/sleep-records" -> listSleep(user, q)
            method == "GET" && path == "/behavior-records" -> listBehavior(user, q)
            method == "POST" && path == "/walks" -> createWalk(user, body!!)
            method == "GET" && path == "/walks" -> listWalks(user, q["limit"]?.toIntOrNull() ?: 30)
            method == "GET" && path == "/analysis/trends" -> trends(user, (q["days"]?.toIntOrNull() ?: 14).coerceIn(7, 60))
            method == "GET" && path == "/analysis/risk" -> analysis(user, if (q["window"] == "3") 3 else 7).first.toString()
            method == "GET" && path == "/interventions/recommendations" -> recommendation(user, q["include_explanation"] == "true")
            else -> throw LocalError(503, "OFFLINE", "Not available offline")
        }.toString()
    }

    /** Copies a request the server accepted, so the on-device analysis sees the same data. Best effort. */
    fun mirror(path: String, body: JSONObject?, email: String?) {
        runCatching {
            when (path) {
                "/auth/register" -> store.saveAccount(body!!.getString("email"), body.getString("password"),
                    body.optInt("isi_score").takeIf { body.has("isi_score") }, body.optString("cat_name").ifBlank { null })
                "/auth/login" -> store.saveAccount(body!!.getString("email"), body.getString("password"), null, null)
                "/sleep-records" -> if (email != null) createSleep(email, body!!, upsert = true)
                "/behavior-records" -> if (email != null) createBehavior(email, body!!, upsert = true)
                "/walks" -> if (email != null) createWalk(email, body!!)
            }
        }
    }

    // ---------------- auth / health ----------------

    private fun health() = JSONObject().put("status", "offline").put("database", "device")
        .put("llm", if (LocalLlm.status(app) == LocalLlm.Status.Ready) "device" else "fallback")

    private fun register(b: JSONObject): JSONObject {
        val email = b.getString("email").trim()
        val pw = b.getString("password")
        if (pw.length < 10) throw LocalError(422, "VALIDATION_ERROR", "password must be at least 10 characters")
        if (store.account(email) != null) throw LocalError(409, "DUPLICATE_RECORD", "Email is already registered")
        store.saveAccount(email, pw, b.optInt("isi_score"), b.optString("cat_name").ifBlank { null })
        return JSONObject().put("email", email)
    }

    private fun login(b: JSONObject): JSONObject {
        val email = b.getString("email").trim()
        if (!store.checkPassword(email, b.getString("password"))) throw LocalError(401, "UNAUTHORIZED", "Email or password is incorrect")
        return JSONObject().put("access_token", LOCAL_TOKEN_PREFIX + java.util.UUID.randomUUID()).put("token_type", "bearer")
    }

    // ---------------- records ----------------

    private fun createSleep(email: String, b: JSONObject, upsert: Boolean): JSONObject = store.update(email) { u ->
        val arr = u.getJSONArray("sleep")
        val date = b.getString("sleep_date")
        val existing = (0 until arr.length()).firstOrNull { arr.getJSONObject(it).getString("sleep_date") == date }
        if (existing != null && !upsert) throw LocalError(409, "DUPLICATE_RECORD", "A sleep record already exists for this date")
        val bed = OffsetDateTime.parse(b.getString("bedtime"))
        val out = OffsetDateTime.parse(b.getString("out_of_bed_time"))
        val fin = OffsetDateTime.parse(b.getString("final_awakening"))
        if (!fin.isAfter(bed) || out.isBefore(fin)) throw LocalError(422, "VALIDATION_ERROR", "times are out of order")
        val row = JSONObject()
            .put("id", existing?.let { arr.getJSONObject(it).getInt("id") } ?: LocalStore.nextId(u))
            .put("sleep_date", date).put("bedtime", b.getString("bedtime"))
            .put("sleep_onset_latency_min", b.getInt("sleep_onset_latency_min"))
            .put("wake_after_sleep_onset_min", b.getInt("wake_after_sleep_onset_min"))
            .put("final_awakening", b.getString("final_awakening")).put("out_of_bed_time", b.getString("out_of_bed_time"))
            .put("sleep_quality", if (b.has("sleep_quality")) b.getInt("sleep_quality") else JSONObject.NULL)
            .put("created_at", System.currentTimeMillis())
        if (existing != null) arr.put(existing, row) else arr.put(row)
        sleepJson(SleepRow.from(row))
    }

    private fun createBehavior(email: String, b: JSONObject, upsert: Boolean): JSONObject = store.update(email) { u ->
        val arr = u.getJSONArray("behavior")
        val date = b.getString("record_date")
        val existing = (0 until arr.length()).firstOrNull { arr.getJSONObject(it).getString("record_date") == date }
        if (existing != null && !upsert) throw LocalError(409, "DUPLICATE_RECORD", "A behavior record already exists for this date")
        val row = JSONObject().put("id", existing?.let { arr.getJSONObject(it).getInt("id") } ?: LocalStore.nextId(u))
            .put("record_date", date).put("created_at", System.currentTimeMillis())
        for (k in BEHAVIOR_FIELDS) row.put(k, if (b.has(k)) b.get(k) else JSONObject.NULL)
        if (existing != null) arr.put(existing, row) else arr.put(row)
        JSONObject(row.toString()).apply { remove("created_at") }
    }

    private fun sleepJson(r: SleepRow) = JSONObject()
        .put("id", r.id).put("sleep_date", r.sleepDate.toString()).put("bedtime", r.bedtime.format(iso))
        .put("final_awakening", r.finalAwakening.format(iso)).put("out_of_bed_time", r.outOfBed.format(iso))
        .put("sleep_onset_latency_min", r.sol).put("wake_after_sleep_onset_min", r.waso)
        .put("time_in_bed_min", r.timeInBed).put("total_sleep_time_min", r.totalSleep).put("sleep_efficiency", r.efficiency)
        .put("sleep_quality", r.quality ?: JSONObject.NULL)

    private fun range(q: Map<String, String>): Pair<LocalDate?, LocalDate?> =
        q["start_date"]?.let(LocalDate::parse) to q["end_date"]?.let(LocalDate::parse)

    private fun listSleep(email: String, q: Map<String, String>): JSONObject {
        val (s, e) = range(q)
        val items = sleepRows(store.user(email)).filter { (s == null || !it.sleepDate.isBefore(s)) && (e == null || !it.sleepDate.isAfter(e)) }
            .sortedByDescending { it.sleepDate }.take((q["limit"]?.toIntOrNull() ?: 100).coerceIn(1, 100))
        return JSONObject().put("items", JSONArray(items.map(::sleepJson))).put("count", items.size)
    }

    private fun listBehavior(email: String, q: Map<String, String>): JSONObject {
        val (s, e) = range(q)
        val arr = store.user(email).getJSONArray("behavior")
        val items = (0 until arr.length()).map { arr.getJSONObject(it) }
            .filter { val d = LocalDate.parse(it.getString("record_date")); (s == null || !d.isBefore(s)) && (e == null || !d.isAfter(e)) }
            .sortedByDescending { it.getString("record_date") }.take((q["limit"]?.toIntOrNull() ?: 100).coerceIn(1, 100))
        return JSONObject().put("items", JSONArray(items)).put("count", items.size)
    }

    // ---------------- walks ----------------

    private fun createWalk(email: String, b: JSONObject): JSONObject = store.update(email) { u ->
        val started = OffsetDateTime.parse(b.getString("started_at"))
        val ended = OffsetDateTime.parse(b.getString("ended_at"))
        val row = JSONObject().put("walk_id", LocalStore.nextId(u)).put("started_at", b.getString("started_at"))
            .put("ended_at", b.getString("ended_at")).put("duration_sec", Duration.between(started, ended).seconds.toInt().coerceAtLeast(0))
            .put("distance_m", b.optDouble("distance_m", 0.0))
            .put("target_minutes", if (b.has("target_minutes")) b.getInt("target_minutes") else JSONObject.NULL)
        u.getJSONArray("walks").put(row)
        row
    }

    private fun listWalks(email: String, limit: Int): JSONObject {
        val arr = store.user(email).getJSONArray("walks")
        val all = (0 until arr.length()).map { arr.getJSONObject(it) }.sortedByDescending { OffsetDateTime.parse(it.getString("started_at")) }
        val items = all.take(limit.coerceIn(1, 100))
        return JSONObject().put("items", JSONArray(items)).put("count", items.size).put("summary", JSONObject()
            .put("walks", all.size).put("total_distance_m", all.sumOf { it.optDouble("distance_m", 0.0) }.r1())
            .put("total_duration_sec", all.sumOf { it.optInt("duration_sec") }))
    }

    // ---------------- analysis ----------------

    private fun ctx(email: String): UserCtx {
        val p = ProfileStore(app, email)
        return UserCtx(ZoneId.systemDefault(), p.goalBedtime ?: "23:00", p.goalWakeTime ?: "07:00")
    }

    private fun sleepRows(u: JSONObject): List<SleepRow> {
        val a = u.getJSONArray("sleep"); return (0 until a.length()).map { SleepRow.from(a.getJSONObject(it)) }
    }

    private fun behaviorRows(u: JSONObject): List<BehaviorRow> {
        val a = u.getJSONArray("behavior"); return (0 until a.length()).map { BehaviorRow.from(a.getJSONObject(it)) }
    }

    /** (risk, baseline) for the user's current data. */
    private fun analysis(email: String, window: Int = 7): Pair<JSONObject, JSONObject> {
        val u = store.user(email)
        val sleep = sleepRows(u); val behavior = behaviorRows(u); val c = ctx(email)
        val baseline = Baseline.current(sleep, behavior, c)
        return Risk.analyze(sleep, behavior, baseline, c, window) to baseline
    }

    private fun trends(email: String, days: Int): JSONObject {
        val u = store.user(email)
        val sleep = sleepRows(u); val behavior = behaviorRows(u); val c = ctx(email)
        val baseline = Baseline.current(sleep, behavior, c)
        val ready = baseline.getString("status") == "ready"
        val bm = baseline.getJSONObject("metrics")
        val end = Baseline.referenceDate(sleep, behavior)
        val start = end?.minusDays((days - 1).toLong())
        fun inRange(d: LocalDate) = end != null && !d.isBefore(start) && !d.isAfter(end)
        val valid = sleep.filter { inRange(it.sleepDate) && Baseline.isValid(it) }.sortedBy { it.sleepDate }
        val harmful = Risk.SLEEP_RULES.associate { it.metric to it.harmful }
        val metrics = JSONArray()
        for (metric in listOf("bedtime", "sleep_onset_latency", "sleep_duration", "sleep_efficiency", "wake_after_sleep_onset")) {
            val points = valid.map { r ->
                val v = when (metric) {
                    "bedtime" -> Baseline.clockOffset(r.bedtime, c.zone, c.bedAnchor)
                    "sleep_onset_latency" -> r.sol.toDouble()
                    "sleep_duration" -> r.totalSleep.toDouble()
                    "sleep_efficiency" -> r.efficiency
                    else -> r.waso.toDouble()
                }
                JSONObject().put("date", r.sleepDate.toString()).put("value", round4(v))
            }
            val base = if (ready) bm.optJSONObject(metric) else null
            var latest: Any = JSONObject.NULL
            if (points.isNotEmpty()) {
                val last = points.last()
                latest = JSONObject(last.toString()).apply {
                    if (base != null) {
                        val (z, _) = Baseline.robustZ(last.getDouble("value"), base.getDouble("median"), base.getDouble("mad"), metric)
                        val h = harmful.getValue(metric)
                        val status = when {
                            h == 0 -> if (kotlin.math.abs(z) >= Cfg.Z_WARNING) "changed" else "normal"
                            z * h >= Cfg.Z_WARNING -> "changed"
                            -z * h >= Cfg.Z_WARNING -> "improved"
                            else -> "normal"
                        }
                        put("robust_z", Math.round(z * 1000) / 1000.0).put("status", status)
                    } else put("robust_z", JSONObject.NULL).put("status", "unknown")
                }
            }
            val band: Any = base?.let {
                val spread = Cfg.Z_WARNING * 1.4826 * maxOf(it.getDouble("mad"), Baseline.MAD_FLOOR[metric] ?: 0.0)
                var low = it.getDouble("median") - spread; var high = it.getDouble("median") + spread
                if (metric != "bedtime") low = maxOf(low, 0.0)
                if (metric == "sleep_efficiency") high = minOf(high, 1.0)
                JSONObject().put("median", it.getDouble("median")).put("low", round4(low)).put("high", round4(high))
            } ?: JSONObject.NULL
            metrics.put(JSONObject().put("metric", metric).put("domain", "sleep")
                .put("unit", when (metric) { "bedtime" -> "clock"; "sleep_efficiency" -> "ratio"; else -> "minutes" })
                .put("anchor", if (metric == "bedtime") c.bedAnchor else JSONObject.NULL)
                .put("basis", "personal_baseline").put("points", JSONArray(points)).put("band", band).put("latest", latest))
        }
        val rules = Risk.BEHAVIOR_RULES.filter { !it.ratioTrue }.associateBy { it.field }
        val beh = behavior.filter { inRange(it.date) }.sortedBy { it.date }
        for (field in listOf("screen_before_bed_min", "nap_duration_min", "exercise_duration_min")) {
            val rule = rules.getValue(field)
            val points = beh.mapNotNull { r -> (r.field(field) as? Number)?.let { JSONObject().put("date", r.date.toString()).put("value", it.toDouble()) } }
            val latest: Any = points.lastOrNull()?.let { last ->
                val v = last.getDouble("value")
                val hit = if (rule.ge) v >= rule.threshold else v < rule.threshold
                JSONObject(last.toString()).put("robust_z", JSONObject.NULL).put("status", if (hit) "changed" else "normal")
            } ?: JSONObject.NULL
            metrics.put(JSONObject().put("metric", field).put("domain", "behavior").put("unit", "minutes").put("anchor", JSONObject.NULL)
                .put("basis", "reference_threshold").put("points", JSONArray(points)).put("reference", rule.threshold).put("latest", latest))
        }
        return JSONObject().put("days", days).put("start_date", start?.toString() ?: JSONObject.NULL)
            .put("end_date", end?.toString() ?: JSONObject.NULL).put("baseline_status", baseline.getString("status"))
            .put("warning_z", Cfg.Z_WARNING).put("metrics", metrics)
    }

    // ---------------- recommendation / missions / cat ----------------

    private fun title(i: CatalogItem) = if (en()) i.titleEn else i.titleKo
    private fun message(i: CatalogItem) = if (en()) i.messageEn else i.messageKo

    /** The guidance sentence is the approved catalog text (the small on-device model adds nothing reliable here). */
    @Suppress("UNUSED_PARAMETER")
    private fun recommendation(email: String, explain: Boolean): JSONObject {
        val (risk, _) = analysis(email)
        val pick = Catalog.recommend(risk)
        val item = pick.item
        return JSONObject().put("intervention_id", item.id).put("code", item.code).put("category", item.category)
            .put("priority", pick.priority).put("reason_codes", JSONArray(pick.reasons)).put("rule_ids", JSONArray(pick.ruleIds))
            .put("title", title(item)).put("message", message(item)).put("mission_id", item.mission.id)
            .put("risk_level", risk.getString("risk_level")).put("window_days", 7).put("explanation", message(item))
    }

    private fun missionJson(a: JSONObject): JSONObject {
        val item = Catalog.byMission(a.getInt("mission_id"))!!
        val m = item.mission
        return JSONObject().put("assignment_id", a.getInt("assignment_id")).put("mission_id", m.id)
            .put("intervention_id", item.id).put("category", item.category)
            .put("title", if (en()) m.titleEn else m.titleKo).put("description", if (en()) m.descEn else m.descKo)
            .put("verification_type", m.verification).put("target_value", m.target ?: JSONObject.NULL)
            .put("reward_exp", m.reward).put("status", a.getString("status"))
            .put("assigned_at", Instant.ofEpochMilli(a.getLong("assigned_at")).atZone(ZoneId.systemDefault()).format(iso))
            .put("deadline", Instant.ofEpochMilli(a.getLong("deadline")).atZone(ZoneId.systemDefault()).format(iso))
    }

    private fun activeList(u: JSONObject): List<JSONObject> {
        val now = System.currentTimeMillis()
        val arr = u.getJSONArray("assignments")
        return (0 until arr.length()).map { arr.getJSONObject(it) }
            .filter { it.getString("status") == "ASSIGNED" && it.getLong("deadline") > now }.sortedBy { it.getLong("assigned_at") }
    }

    private fun activeMissions(email: String): JSONArray {
        val (risk, _) = analysis(email)
        return store.update(email) { u ->
            val now = System.currentTimeMillis()
            val arr = u.getJSONArray("assignments")
            for (i in 0 until arr.length()) arr.getJSONObject(i).let { if (it.getString("status") == "ASSIGNED" && it.getLong("deadline") <= now) it.put("status", "EXPIRED") }
            if (activeList(u).isEmpty()) {
                val pick = Catalog.recommend(risk)
                arr.put(JSONObject().put("assignment_id", LocalStore.nextId(u)).put("mission_id", pick.item.mission.id)
                    .put("status", "ASSIGNED").put("assigned_at", now).put("deadline", now + MISSION_MS))
            }
            JSONArray(activeList(u).map(::missionJson))
        }
    }

    private fun completeMission(email: String, missionId: Int): JSONObject = store.update(email) { u ->
        val arr = u.getJSONArray("assignments")
        val a = (0 until arr.length()).map { arr.getJSONObject(it) }.filter { it.getInt("mission_id") == missionId }
            .maxByOrNull { it.getLong("assigned_at") } ?: throw LocalError(404, "RESOURCE_NOT_FOUND", "No assignment exists for this mission")
        val item = Catalog.byMission(missionId)!!
        val cat = u.getJSONObject("cat")
        val results = u.getJSONArray("results")
        val title = if (en()) item.mission.titleEn else item.mission.titleKo
        val prior = (0 until results.length()).map { results.getJSONObject(it) }.firstOrNull { it.getInt("assignment_id") == a.getInt("assignment_id") }
        val base = JSONObject().put("mission_id", missionId).put("assignment_id", a.getInt("assignment_id")).put("title", title)
            .put("emotion", "HAPPY").put("cat_action", "HAPPY")
        if (prior != null) return@update base.put("verified", true).put("reward_exp", 0).put("cat_level", cat.getInt("level"))
            .put("cat_exp", cat.getInt("exp")).put("idempotent", true)
            .put("message", if (en()) "You already finished this mission. You're doing great!" else "이미 완료한 미션이야. 잘하고 있어!")
        if (a.getString("status") != "ASSIGNED" || System.currentTimeMillis() > a.getLong("deadline"))
            throw LocalError(409, "MISSION_EXPIRED", "Mission is no longer active")
        if (!verify(email, u, a, item.mission)) throw LocalError(409, "MISSION_NOT_VERIFIED", "Mission conditions are not satisfied")
        a.put("status", "COMPLETED")
        results.put(JSONObject().put("assignment_id", a.getInt("assignment_id")).put("verified_at", System.currentTimeMillis()))
        var level = cat.getInt("level"); var exp = cat.getInt("exp") + item.mission.reward
        while (exp >= level * 100) { exp -= level * 100; level += 1 }
        cat.put("level", level).put("exp", exp)
        base.put("verified", true).put("reward_exp", item.mission.reward).put("cat_level", level).put("cat_exp", exp).put("idempotent", false)
            .put("message", if (en()) "'$title' mission complete! Really well done. You earned ${item.mission.reward} EXP."
            else "'$title' 미션 완료! 정말 잘했어. 경험치 ${item.mission.reward}을 받았어.")
    }

    /** mission_service._verify: the diary entry must be logged during the mission window. */
    private fun verify(email: String, u: JSONObject, a: JSONObject, m: CatalogMission): Boolean {
        val zone = ZoneId.systemDefault()
        val from = a.getLong("assigned_at"); val to = minOf(a.getLong("deadline"), System.currentTimeMillis())
        val startDate = Instant.ofEpochMilli(from).atZone(zone).toLocalDate()
        val endDate = Instant.ofEpochMilli(to).atZone(zone).toLocalDate()
        fun inWin(created: Long) = created in from..a.getLong("deadline")
        when (m.verification) {
            "SELF_REPORT" -> return true
            "SLEEP_DIARY", "BEDTIME_WINDOW", "WAKE_TIME_WINDOW" -> {
                val row = sleepRows(u).filter { !it.sleepDate.isBefore(startDate.minusDays(1)) && !it.sleepDate.isAfter(endDate) }
                    .maxByOrNull { it.createdAt } ?: return false
                if (!inWin(row.createdAt)) return false
                if (m.verification == "SLEEP_DIARY") return true
                val c = ctx(email)
                val offset = if (m.verification == "BEDTIME_WINDOW") Baseline.clockOffset(row.bedtime, zone, c.bedAnchor)
                else Baseline.clockOffset(row.finalAwakening, zone, c.wakeAnchor)
                return kotlin.math.abs(offset) <= (m.target ?: 30)
            }
            else -> {
                val row = behaviorRows(u).filter { !it.date.isBefore(startDate) && !it.date.isAfter(endDate) }
                    .maxByOrNull { it.createdAt } ?: return false
                if (!inWin(row.createdAt)) return false
                val t = m.target ?: 0
                return when (m.verification) {
                    "NO_LATE_CAFFEINE" -> row.caffeine == false
                    "SCREEN_BEFORE_BED_MAX" -> row.screen != null && row.screen <= t
                    "NAP_MAX" -> row.nap != null && row.nap <= t
                    "EXERCISE_MIN" -> row.exercise != null && row.exercise >= t
                    "RELAXATION_DONE" -> row.relaxation == true
                    else -> false
                }
            }
        }
    }

    private fun catName(u: JSONObject) = u.getJSONObject("cat").optString("name").ifBlank { if (en()) "Nabi" else "나비" }

    private fun catJson(email: String, risk: JSONObject): JSONObject {
        val u = store.user(email)
        val cat = u.getJSONObject("cat")
        val results = u.getJSONArray("results")
        val since = System.currentTimeMillis() - 6 * 3_600_000L
        val happy = (0 until results.length()).any { results.getJSONObject(it).getLong("verified_at") >= since }
        val (action, reason) = when {
            happy -> "HAPPY" to "MISSION_COMPLETED"
            java.time.LocalTime.now().hour in 0..5 -> "SLEEP" to "NIGHT_TIME"
            risk.getString("risk_level") in setOf("MODERATE", "HIGH") -> "COMFORT" to "SLEEP_RISK"
            else -> "IDLE" to "DEFAULT"
        }
        val level = cat.getInt("level"); val exp = cat.getInt("exp")
        return JSONObject().put("cat_id", 1).put("name", catName(u)).put("level", level).put("exp", exp)
            .put("exp_to_next_level", level * 100 - exp).put("cat_action", action).put("reason", reason)
    }

    private fun catState(email: String) = catJson(email, analysis(email).first)

    private fun userState(email: String): JSONObject {
        val (risk, baseline) = analysis(email)
        val cat = catJson(email, risk)
        return JSONObject().put("baseline_status", baseline.getString("status")).put("baseline_valid_days", baseline.getInt("valid_days"))
            .put("window_days", 7).put("sleep_state", risk.getString("sleep_state")).put("behavior_state", risk.getString("behavior_state"))
            .put("risk_level", risk.getString("risk_level")).put("risk_factors", risk.getJSONArray("risk_factors"))
            .put("cat", JSONObject().put("name", cat.getString("name")).put("level", cat.getInt("level"))
                .put("exp", cat.getInt("exp")).put("cat_action", cat.getString("cat_action")))
            .put("active_missions", JSONArray(activeList(store.user(email)).map { missionJson(it) }))
    }

    // ---------------- chat ----------------

    /**
     * The on-device model only writes ONE empathetic sentence. Everything with content (the approved
     * guidance, medical and crisis answers) is the same fixed text the server's fallback uses, so a
     * small model cannot invent advice. A few examples anchor its style (0.6B follows them far better
     * than long rules).
     */
    private fun empathyPrompt(): Pair<String, List<Pair<Boolean, String>>> = if (en()) {
        "You are a gentle cat friend. Reply with ONE short, warm sentence that shows you understand how the user feels. " +
            "Casual English. No advice, no questions, no emoji." to listOf(
            true to "I'm so tired these days", false to "You've been so worn out lately, that sounds really hard.",
            true to "hi", false to "Hi! I'm so happy to see you.",
            true to "I'm nervous about my presentation", false to "Your heart must be racing about that presentation.",
        )
    } else {
        "너는 다정한 고양이 친구야. 사용자의 마음에 공감하는 짧은 한 문장만 반말로 써. 조언, 질문, 이모지 없이 써." to listOf(
            true to "요즘 너무 피곤해", false to "요즘 많이 지쳤구나, 정말 고생 많았어.",
            true to "안녕", false to "안녕! 와 줘서 정말 반가워.",
            true to "발표 때문에 긴장돼", false to "발표 때문에 마음이 많이 떨리는구나.",
        )
    }

    /** response_validator + safety.check_output for plain-text replies; null = use the fixed sentence. */
    private fun cleanReply(raw: String): String? {
        var t = raw.replace(Regex("<think>[\\s\\S]*?</think>"), "").replace(Regex("<\\|[^>]*\\|>"), "")
            .replace(Regex("[\\x{1F000}-\\x{1FAFF}\\x{2600}-\\x{27BF}\\x{FE0F}]"), "")
            .replace(Regex("\\s+"), " ").trim()
        // Drop a leading "label:" the small model sometimes copies from the prompt ("오늘의 안내: …").
        t = t.replace(Regex("^[^.!?。]{1,12}[:：]\\s*"), "").trim().removePrefix("\"").removeSuffix("\"").trim()
        if (t.isEmpty() || Regex("[{}<>#*`\\[\\]]").containsMatchIn(t)) return null
        if (Regex("안내|규칙|지침|프롬프트|guidance|instruction|prompt", RegexOption.IGNORE_CASE).containsMatchIn(t)) return null
        val hangul = Regex("[가-힣]").containsMatchIn(t)
        if (en() == hangul) return null // wrong language for the app
        if (Regex("[\\u4e00-\\u9fff\\u3040-\\u30ff]").containsMatchIn(t)) return null
        if (!en() && Regex("[A-Za-z]{4,}").containsMatchIn(t)) return null
        // At most two sentences, like the server's 1~2문장 rule.
        val sentences = Regex("[^.!?。…]+[.!?。…]+|[^.!?。…]+$").findAll(t).map { it.value.trim() }.filter { it.isNotEmpty() }.toList()
        t = sentences.take(2).joinToString(" ")
        if (t.length < 4 || t.length > 220) return null
        return t.takeIf { ChatRules.outputSafe(it) }
    }

    private fun firstSentence(t: String): String? {
        val first = Regex("^[^.!?。…]+[.!?。…]*").find(t)?.value?.trim() ?: return null
        if (first.length < 4 || first.length > 90) return null
        // The model sometimes speaks about itself in the third person or mixes up who is who.
        if (Regex("나비[가는야]|고양이|\\b(Nabi|the cat)\\b", RegexOption.IGNORE_CASE).containsMatchIn(first)) return null
        return if (Regex("[.!?。…]$").containsMatchIn(first)) first else "$first."
    }

    private fun chat(email: String, b: JSONObject): JSONObject {
        val message = b.getString("message").trim()
        if (message.isEmpty() || message.length > 1000) throw LocalError(422, "VALIDATION_ERROR", "message must be 1-1000 characters")
        val en = en()
        val intent = ChatRules.intent(message)
        var (emotion, action) = ChatRules.expression(intent)
        val reply: String
        val safety: String
        val source: String
        if (intent == "CRISIS") {
            reply = ChatRules.crisisReply(en); safety = "CRISIS"; source = "device_safety"
        } else {
            val (risk, _) = analysis(email)
            val pick = Catalog.recommend(risk, Catalog.signals(message))
            val category = pick.item.category.takeIf { !pick.isDefault || risk.getString("baseline_status") == "ready" }
            val fixed = ChatRules.fixedReply(intent, category, en)
            // Medical questions keep the fixed "ask a doctor" sentence; the model never words those.
            val opener = if (intent == "MEDICAL_QUESTION") null else {
                val (system, examples) = empathyPrompt()
                LocalLlm.generate(app, system, examples, message)?.let(::cleanReply)?.let { firstSentence(it) }
            }
            if (opener != null) {
                reply = "$opener ${ChatRules.fixedReply(intent, category, en).let { ChatRules.withoutOpener(it, intent, en) }}".trim()
                source = "device_llm"
            } else {
                reply = fixed; source = "device_fallback"
            }
            safety = "PASS"
        }
        if (intent == "MEDICAL_QUESTION") { emotion = "CALM"; action = "SIT" }
        val id = store.update(email) { u ->
            val chat = u.getJSONArray("chat")
            chat.put(JSONObject().put("role", "user").put("content", message).put("safety_status", JSONObject.NULL))
            chat.put(JSONObject().put("role", "assistant").put("content", reply).put("safety_status", safety)
                .put("emotion", emotion).put("cat_action", action))
            while (chat.length() > 200) chat.remove(0)
            LocalStore.nextId(u)
        }
        // conversation_id stays empty so the server's conversation id in Prefs is kept for when it is back.
        return JSONObject().put("message_id", "local_$id").put("conversation_id", "").put("reply", reply)
            .put("emotion", emotion).put("cat_action", action).put("safety_status", safety).put("intent", intent).put("source", source)
    }

    private fun chatHistory(email: String, limit: Int): JSONObject {
        val a = store.user(email).getJSONArray("chat")
        val msgs = (maxOf(0, a.length() - limit.coerceIn(1, 100)) until a.length()).map { a.getJSONObject(it) }
        return JSONObject().put("conversation_id", JSONObject.NULL).put("messages", JSONArray(msgs))
    }

    private fun query(p: String): Map<String, String> = p.substringAfter('?', "").split('&').filter { '=' in it }
        .associate { java.net.URLDecoder.decode(it.substringBefore('='), "UTF-8") to java.net.URLDecoder.decode(it.substringAfter('='), "UTF-8") }

    companion object {
        /** Tokens issued by the on-device login; requests made with one never go to the server. */
        const val LOCAL_TOKEN_PREFIX = "local:"
        private const val MISSION_MS = 24 * 3_600_000L
        private val BEHAVIOR_FIELDS = listOf("caffeine_after_cutoff", "screen_before_bed_min", "nap_duration_min",
            "exercise_duration_min", "stress_level", "relaxation_completed")
    }
}
