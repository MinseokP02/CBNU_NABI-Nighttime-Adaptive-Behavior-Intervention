package com.cbnu.nabi.data.local

import org.json.JSONObject
import java.time.Duration
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt

/*
 * Kotlin port of the backend's rule engine, used only when the server is unreachable.
 * Same thresholds and rules as:
 *   backend/app/services/baseline_service.py  (personal baseline: median + MAD)
 *   backend/app/services/risk_service.py      (sleep_state / behavior_state / risk_level)
 *   backend/app/services/intervention_service.py (approved CBT-I catalog, rule table)
 *   backend/app/services/trend_service.py     (chart data)
 * If a threshold changes on the server, change it here too.
 */

// ---------------- settings (backend/app/core/config.py) ----------------
internal object Cfg {
    const val BASELINE_WINDOW_DAYS = 14
    const val BASELINE_MIN_VALID_DAYS = 10
    const val VALID_MIN_TIB = 180
    const val VALID_MAX_TIB = 960
    const val Z_WARNING = 2.0
    const val Z_HIGH = 3.0
    const val IRREGULAR_RANGE_MIN = 120.0
    const val RISK_WINDOW_MAX_DAYS = 7L
    const val ANALYSIS_VERSION = "1.0-device"
}

// ---------------- rows ----------------
internal data class SleepRow(
    val id: Int, val sleepDate: LocalDate, val bedtime: OffsetDateTime, val sol: Int, val waso: Int,
    val finalAwakening: OffsetDateTime, val outOfBed: OffsetDateTime, val quality: Int?, val createdAt: Long,
) {
    val timeInBed: Int get() = Duration.between(bedtime, outOfBed).toMinutes().toInt()
    val totalSleep: Int get() = max(Duration.between(bedtime, finalAwakening).toMinutes().toInt() - sol - waso, 0)
    val efficiency: Double get() = if (timeInBed > 0) Math.round(totalSleep.toDouble() / timeInBed * 10_000) / 10_000.0 else 0.0

    companion object {
        fun from(j: JSONObject) = SleepRow(
            j.getInt("id"), LocalDate.parse(j.getString("sleep_date")), OffsetDateTime.parse(j.getString("bedtime")),
            j.getInt("sleep_onset_latency_min"), j.getInt("wake_after_sleep_onset_min"),
            OffsetDateTime.parse(j.getString("final_awakening")), OffsetDateTime.parse(j.getString("out_of_bed_time")),
            if (j.isNull("sleep_quality") || !j.has("sleep_quality")) null else j.getInt("sleep_quality"), j.getLong("created_at"),
        )
    }
}

internal data class BehaviorRow(
    val id: Int, val date: LocalDate, val caffeine: Boolean?, val screen: Int?, val nap: Int?,
    val exercise: Int?, val stress: Int?, val relaxation: Boolean?, val createdAt: Long,
) {
    fun field(name: String): Any? = when (name) {
        "caffeine_after_cutoff" -> caffeine
        "screen_before_bed_min" -> screen
        "nap_duration_min" -> nap
        "exercise_duration_min" -> exercise
        "stress_level" -> stress
        "relaxation_completed" -> relaxation
        else -> null
    }

    companion object {
        private fun JSONObject.intOrNull(k: String) = if (!has(k) || isNull(k)) null else getInt(k)
        private fun JSONObject.boolOrNull(k: String) = if (!has(k) || isNull(k)) null else getBoolean(k)
        fun from(j: JSONObject) = BehaviorRow(
            j.getInt("id"), LocalDate.parse(j.getString("record_date")), j.boolOrNull("caffeine_after_cutoff"),
            j.intOrNull("screen_before_bed_min"), j.intOrNull("nap_duration_min"), j.intOrNull("exercise_duration_min"),
            j.intOrNull("stress_level"), j.boolOrNull("relaxation_completed"), j.getLong("created_at"),
        )
    }
}

/** User context the rules need: the phone's zone and the anchors for clock-time metrics. */
internal data class UserCtx(val zone: ZoneId, val bedAnchor: String, val wakeAnchor: String)

// ---------------- baseline ----------------
internal object Baseline {
    val METRICS = listOf("sleep_duration", "sleep_efficiency", "sleep_onset_latency", "wake_after_sleep_onset", "bedtime", "wake_time")
    val MAD_FLOOR = mapOf(
        "sleep_duration" to 15.0, "sleep_efficiency" to 0.02, "sleep_onset_latency" to 5.0,
        "wake_after_sleep_onset" to 5.0, "bedtime" to 15.0, "wake_time" to 15.0,
    )

    fun clockOffset(t: OffsetDateTime, zone: ZoneId, anchor: String): Double {
        val local = t.atZoneSameInstant(zone)
        val actual = local.hour * 60 + local.minute + local.second / 60.0
        val (h, m) = anchor.split(":").map { it.trim().toInt() }
        return Math.floorMod(((actual - (h * 60 + m) + 720) * 1000).toLong(), 1_440_000L) / 1000.0 - 720
    }

    fun isValid(r: SleepRow) = r.timeInBed in Cfg.VALID_MIN_TIB..Cfg.VALID_MAX_TIB

    fun values(rows: List<SleepRow>, u: UserCtx): Map<String, MutableList<Double>> {
        val v = METRICS.associateWith { mutableListOf<Double>() }
        for (r in rows.filter(::isValid)) {
            v.getValue("sleep_duration") += r.totalSleep.toDouble()
            v.getValue("sleep_efficiency") += r.efficiency
            v.getValue("sleep_onset_latency") += r.sol.toDouble()
            v.getValue("wake_after_sleep_onset") += r.waso.toDouble()
            v.getValue("bedtime") += clockOffset(r.bedtime, u.zone, u.bedAnchor)
            v.getValue("wake_time") += clockOffset(r.finalAwakening, u.zone, u.wakeAnchor)
        }
        return v
    }

    fun robustZ(value: Double, center: Double, mad: Double, metric: String): Pair<Double, Boolean> {
        val floor = MAD_FLOOR[metric] ?: 0.0
        val eff = max(mad, floor)
        if (eff <= 0) return 0.0 to true
        val z = (value - center) / (1.4826 * eff)
        return z.coerceIn(-10.0, 10.0) to (mad < floor)
    }

    fun referenceDate(sleep: List<SleepRow>, behavior: List<BehaviorRow>): LocalDate? =
        listOfNotNull(sleep.maxOfOrNull { it.sleepDate }, behavior.maxOfOrNull { it.date }).maxOrNull()

    /** {status, valid_days, metrics: {metric: {median, mad}}}. Same window rule as the server. */
    fun current(sleep: List<SleepRow>, behavior: List<BehaviorRow>, u: UserCtx): JSONObject {
        val ref = referenceDate(sleep, behavior)
        val first = sleep.minOfOrNull { it.sleepDate }
        var rows = emptyList<SleepRow>()
        if (ref != null && first != null) {
            val rollingEnd = ref.minusDays(Cfg.RISK_WINDOW_MAX_DAYS)
            val rollingStart = rollingEnd.minusDays((Cfg.BASELINE_WINDOW_DAYS - 1).toLong())
            val (s, e) = if (!first.isAfter(rollingStart)) rollingStart to rollingEnd
            else first to first.plusDays((Cfg.BASELINE_WINDOW_DAYS - 1).toLong())
            rows = sleep.filter { !it.sleepDate.isBefore(s) && !it.sleepDate.isAfter(e) }
        }
        val values = values(rows, u)
        val valid = values.getValue("sleep_duration").size
        val metrics = JSONObject()
        if (valid >= Cfg.BASELINE_MIN_VALID_DAYS) {
            for ((metric, samples) in values) {
                val c = median(samples)
                val mad = median(samples.map { abs(it - c) })
                metrics.put(metric, JSONObject().put("median", round4(c)).put("mad", round4(mad)).put("sample_count", samples.size))
            }
        }
        return JSONObject().put("status", if (metrics.length() > 0) "ready" else "collecting")
            .put("valid_days", valid).put("metrics", metrics)
    }
}

internal fun median(xs: List<Double>): Double {
    if (xs.isEmpty()) return 0.0
    val s = xs.sorted()
    val n = s.size
    return if (n % 2 == 1) s[n / 2] else (s[n / 2 - 1] + s[n / 2]) / 2
}

internal fun round4(x: Double) = Math.round(x * 10_000) / 10_000.0

// ---------------- risk (risk_service.py) ----------------
internal object Risk {
    data class SleepRule(val code: String, val metric: String, val harmful: Int, val reference: Double? = null, val severe: Double? = null)

    val SLEEP_RULES = listOf(
        SleepRule("PROLONGED_SLEEP_ONSET", "sleep_onset_latency", +1, 30.0, 60.0),
        SleepRule("FREQUENT_NIGHT_AWAKENING", "wake_after_sleep_onset", +1, 30.0, 60.0),
        SleepRule("LOW_SLEEP_EFFICIENCY", "sleep_efficiency", -1, 0.85, 0.75),
        SleepRule("SHORT_SLEEP_DURATION", "sleep_duration", -1),
        SleepRule("IRREGULAR_BEDTIME", "bedtime", 0),
        SleepRule("IRREGULAR_WAKE_TIME", "wake_time", 0),
    )
    private val SLEEP_ORDER = SLEEP_RULES.map { it.code } + "POOR_SLEEP_QUALITY"

    data class BehaviorRule(val code: String, val field: String, val ratioTrue: Boolean, val ge: Boolean, val threshold: Double)

    val BEHAVIOR_RULES = listOf(
        BehaviorRule("LATE_CAFFEINE", "caffeine_after_cutoff", true, true, 0.25),
        BehaviorRule("EXCESSIVE_PRE_BED_SCREEN", "screen_before_bed_min", false, true, 60.0),
        BehaviorRule("LONG_DAYTIME_NAP", "nap_duration_min", false, true, 30.0),
        BehaviorRule("HIGH_STRESS", "stress_level", false, true, 4.0),
        BehaviorRule("LOW_PHYSICAL_ACTIVITY", "exercise_duration_min", false, false, 10.0),
    )

    private fun harmfulZ(z: Double, harmful: Int) = if (harmful == 0) abs(z) else z * harmful

    fun analyze(sleepAll: List<SleepRow>, behaviorAll: List<BehaviorRow>, baseline: JSONObject, u: UserCtx, window: Int = 7): JSONObject {
        val ref = Baseline.referenceDate(sleepAll, behaviorAll)
        val start = ref?.minusDays((window - 1).toLong())
        fun inWin(d: LocalDate) = ref != null && !d.isBefore(start) && !d.isAfter(ref)
        val sleep = sleepAll.filter { inWin(it.sleepDate) }
        val behavior = behaviorAll.filter { inWin(it.date) }

        val minDays = ceil(window / 2.0).toInt()
        val values = Baseline.values(sleep, u)
        val validNights = values.getValue("sleep_duration").size
        val quality = sleep.mapNotNull { it.quality }
        val ready = baseline.optString("status") == "ready"
        val bm = baseline.optJSONObject("metrics") ?: JSONObject()

        val sleepFactors = mutableListOf<JSONObject>()
        val metrics = JSONObject()
        var improving = false
        if (validNights >= minDays) {
            for (rule in SLEEP_RULES) {
                val samples = values.getValue(rule.metric)
                if (samples.isEmpty()) continue
                val recent = median(samples)
                val score = JSONObject().put("recent_value", round4(recent)).put("sample_count", samples.size)
                var z: Double? = null
                if (ready && bm.has(rule.metric)) {
                    val base = bm.getJSONObject(rule.metric)
                    val (zz, floored) = Baseline.robustZ(recent, base.getDouble("median"), base.getDouble("mad"), rule.metric)
                    z = zz
                    score.put("baseline_median", base.getDouble("median")).put("baseline_mad", base.getDouble("mad"))
                        .put("robust_z", Math.round(zz * 1000) / 1000.0).put("mad_floor_applied", floored)
                }
                metrics.put(rule.metric, score)
                val hz = z?.let { harmfulZ(it, rule.harmful) }
                val zHit = hz != null && hz >= Cfg.Z_WARNING
                var refHit = false
                var refSevere = false
                if (rule.reference != null) {
                    if (rule.harmful > 0) { refHit = recent > rule.reference; refSevere = recent > (rule.severe ?: Double.MAX_VALUE) }
                    else { refHit = recent < rule.reference; refSevere = recent < (rule.severe ?: -Double.MAX_VALUE) }
                }
                if (rule.harmful == 0 && samples.size >= 2) refHit = (samples.max() - samples.min()) >= Cfg.IRREGULAR_RANGE_MIN
                if (zHit || refHit) {
                    val severe = (hz != null && hz >= Cfg.Z_HIGH) || refSevere
                    sleepFactors += JSONObject().put("code", rule.code).put("domain", "sleep")
                        .put("basis", if (zHit) "personal_baseline" else "reference_threshold")
                        .put("severe", severe).put("metric", rule.metric).put("value", round4(recent))
                        .put("robust_z", z?.let { Math.round(it * 1000) / 1000.0 } ?: JSONObject.NULL)
                } else if (z != null && rule.metric in setOf("sleep_efficiency", "sleep_onset_latency", "wake_after_sleep_onset")) {
                    if (-harmfulZ(z, rule.harmful) >= Cfg.Z_WARNING) improving = true
                }
            }
            if (quality.size >= minDays) {
                val rq = median(quality.map { it.toDouble() })
                metrics.put("sleep_quality", JSONObject().put("recent_value", rq).put("sample_count", quality.size))
                if (rq <= 2) sleepFactors += JSONObject().put("code", "POOR_SLEEP_QUALITY").put("domain", "sleep")
                    .put("basis", "reference_threshold").put("severe", false).put("metric", "sleep_quality").put("value", rq)
                    .put("robust_z", JSONObject.NULL)
            }
        }

        val behaviorFactors = mutableListOf<JSONObject>()
        var behaviorEnough = false
        for (rule in BEHAVIOR_RULES) {
            val samples = behavior.mapNotNull { it.field(rule.field) }
            if (samples.size < minDays) continue
            behaviorEnough = true
            val value = if (rule.ratioTrue) samples.count { it == true }.toDouble() / samples.size
            else median(samples.map { (it as Number).toDouble() })
            metrics.put(rule.field, JSONObject().put("recent_value", round4(value)).put("sample_count", samples.size))
            val hit = if (rule.ge) value >= rule.threshold else value < rule.threshold
            if (hit) behaviorFactors += JSONObject().put("code", rule.code).put("domain", "behavior")
                .put("basis", "reference_threshold").put("severe", false).put("metric", rule.field)
                .put("value", round4(value)).put("robust_z", JSONObject.NULL)
        }

        val sleepState = when {
            validNights < minDays || !ready -> "UNKNOWN"
            sleepFactors.isNotEmpty() -> "DETERIORATING"
            improving -> "IMPROVING"
            else -> "STABLE"
        }
        val behaviorState = if (!behaviorEnough) "UNKNOWN" else when (behaviorFactors.size) { 0 -> "HEALTHY"; 1 -> "CAUTION"; else -> "AT_RISK" }
        val anySevere = sleepFactors.any { it.getBoolean("severe") }
        val riskLevel = when {
            sleepFactors.size >= 3 || (sleepFactors.size >= 2 && anySevere) -> "HIGH"
            sleepFactors.isNotEmpty() || behaviorState == "AT_RISK" -> "MODERATE"
            validNights >= minDays || behaviorEnough -> "LOW"
            else -> "UNKNOWN"
        }
        val ordered = sleepFactors.sortedWith(compareBy({ !it.getBoolean("severe") }, { SLEEP_ORDER.indexOf(it.getString("code")) })) + behaviorFactors
        return JSONObject()
            .put("window_days", window).put("reference_date", ref?.toString() ?: JSONObject.NULL)
            .put("sleep_state", sleepState).put("behavior_state", behaviorState).put("risk_level", riskLevel)
            .put("risk_factors", org.json.JSONArray(ordered.map { it.getString("code") }))
            .put("analysis_version", Cfg.ANALYSIS_VERSION).put("baseline_status", baseline.optString("status"))
            .put("recent_valid_days", JSONObject().put("sleep", validNights).put("behavior", behavior.size))
            .put("factor_details", org.json.JSONArray(ordered)).put("metrics", metrics)
    }
}

// ---------------- intervention catalog + rules (seed_interventions.py, intervention_service.py) ----------------
internal data class CatalogMission(val id: Int, val titleKo: String, val descKo: String, val titleEn: String, val descEn: String,
                                   val verification: String, val target: Int?, val reward: Int)

internal data class CatalogItem(val id: Int, val code: String, val category: String,
                                val titleKo: String, val messageKo: String, val titleEn: String, val messageEn: String,
                                val instruction: String, val mission: CatalogMission)

internal object Catalog {
    val ITEMS = listOf(
        CatalogItem(1, "SC_GET_OUT_OF_BED", "STIMULUS_CONTROL",
            "잠이 안 오면 잠시 침대 밖으로", "20분쯤 지나도 잠이 오지 않으면 잠시 침대에서 나와 조용히 쉬다가, 졸릴 때 다시 누워 보세요.",
            "Get out of bed for a bit if you can't sleep", "If you still can't fall asleep after about 20 minutes, get out of bed, rest quietly, and lie down again when you feel sleepy.",
            "누운 뒤 20분 정도 지나도 잠이 오지 않으면 침대에서 나와 어둡고 조용한 곳에서 쉬다가 졸릴 때 다시 눕도록 안내",
            CatalogMission(1, "20분 규칙 지키고 수면일지 쓰기", "잠이 오지 않으면 20분 뒤 침대에서 나오고, 아침에 수면일지를 기록해요.",
                "Follow the 20-minute rule and log your sleep", "If you can't sleep, get out of bed after 20 minutes, and log your sleep diary in the morning.",
                "SLEEP_DIARY", null, 25)),
        CatalogItem(2, "SC_BED_FOR_SLEEP_ONLY", "STIMULUS_CONTROL",
            "침대는 잠잘 때만", "침대에서는 휴대폰이나 영상 대신 잠만 자고, 졸릴 때 눕는 습관을 만들어 보세요.",
            "Bed is for sleep only", "Use your bed just for sleep instead of your phone or videos, and only lie down when you feel sleepy.",
            "침대에서 휴대폰·TV·업무를 하지 않고 졸릴 때만 눕도록 안내",
            CatalogMission(2, "침대에서 화면 보지 않기", "잠들기 전 화면 사용을 15분 이하로 줄여요.",
                "No screens in bed", "Keep screen time before sleep to 15 minutes or less.", "SCREEN_BEFORE_BED_MAX", 15, 25)),
        CatalogItem(3, "SS_FIXED_WAKE_TIME", "SLEEP_SCHEDULE",
            "같은 시간에 일어나기", "전날 잠을 설쳤더라도 정해 둔 시간에 일어나 보세요. 일정한 기상 시각이 리듬을 잡아 줘요.",
            "Wake up at the same time", "Even after a rough night, try getting up at your set time. A steady wake time keeps your rhythm in place.",
            "전날 잠을 설쳤더라도 이미 정해 둔 기상 시각에 일어나도록 안내. 새 수면 일정을 정해 주지 않음",
            CatalogMission(3, "목표 기상 시각 지키기", "목표 기상 시각 ±30분 안에 일어나고 수면일지를 기록해요.",
                "Keep your target wake time", "Get up within ±30 minutes of your target wake time and log your sleep diary.", "WAKE_TIME_WINDOW", 30, 25)),
        CatalogItem(4, "SS_CONSISTENT_BEDTIME", "SLEEP_SCHEDULE",
            "일정한 취침 준비", "매일 비슷한 시간에 조명을 낮추고 잠자리 준비를 시작해 보세요.",
            "A regular wind-down time", "Try dimming the lights and getting ready for bed at about the same time every day.",
            "매일 비슷한 시각에 취침 준비를 시작하도록 안내. 새 수면 일정을 정해 주지 않음",
            CatalogMission(4, "목표 취침 시각 지키기", "목표 취침 시각 ±30분 안에 잠자리에 들어요.",
                "Keep your target bedtime", "Go to bed within ±30 minutes of your target bedtime.", "BEDTIME_WINDOW", 30, 25)),
        CatalogItem(5, "RX_BREATHING", "RELAXATION",
            "자기 전 이완 호흡", "자기 전 5분 정도 천천히 숨을 쉬면서 어깨와 몸의 긴장을 풀어 보세요.",
            "Relaxing breaths before bed", "Before bed, take about 5 minutes to breathe slowly and let the tension in your shoulders and body go.",
            "취침 전 5~10분 동안 천천히 복식호흡을 하거나 몸의 긴장을 차례로 푸는 이완 활동을 안내",
            CatalogMission(5, "자기 전 10분 이완하기", "잠들기 전 호흡이나 스트레칭으로 10분간 긴장을 풀어요.",
                "Relax for 10 minutes before bed", "Ease your tension for 10 minutes with breathing or stretching before sleep.", "RELAXATION_DONE", null, 20)),
        CatalogItem(6, "CG_WORRY_NOTE", "COGNITIVE",
            "걱정 노트", "잠에 대한 걱정이 떠오르면 종이에 적어 두고, 오늘은 편히 쉬는 것만으로도 충분하다고 생각해 보세요.",
            "Worry notebook", "When sleep worries come up, write them down and remind yourself that simply resting tonight is enough.",
            "잠에 대한 부정적 생각에 공감하고, 자기 전 걱정을 적어 두며 '오늘은 쉬는 것만으로도 괜찮다'는 관점을 지지적으로 안내",
            CatalogMission(6, "자기 전 걱정 노트 쓰기", "잠들기 전 머릿속 걱정을 세 줄로 적어 둬요.",
                "Write a worry note before bed", "Before sleep, write down the worries on your mind in three lines.", "SELF_REPORT", null, 15)),
        CatalogItem(7, "SH_CAFFEINE_CUTOFF", "SLEEP_HYGIENE",
            "오후 카페인 줄이기", "오후 늦게는 커피나 에너지음료 대신 따뜻한 물이나 디카페인 음료를 골라 보세요.",
            "Less caffeine in the afternoon", "Late in the afternoon, pick warm water or a decaf drink instead of coffee or energy drinks.",
            "정해 둔 제한 시각 이후에는 커피·에너지음료 등 카페인을 피하도록 안내",
            CatalogMission(7, "제한 시각 이후 카페인 끊기", "오늘은 제한 시각 이후 카페인을 마시지 않아요.",
                "No caffeine after the cutoff", "No caffeine after your cutoff time today.", "NO_LATE_CAFFEINE", null, 20)),
        CatalogItem(8, "SH_SCREEN_OFF", "SLEEP_HYGIENE",
            "잠들기 전 화면 내려놓기", "잠들기 30분 전에는 휴대폰을 내려놓고 조명을 낮춰 보세요.",
            "Put the screen down before sleep", "Try putting your phone down and dimming the lights 30 minutes before sleep.",
            "취침 전 화면 사용 시간을 줄이고 조명을 낮추도록 안내",
            CatalogMission(8, "취침 전 화면 30분 이하", "잠들기 전 화면 사용을 30분 이하로 줄여요.",
                "30 min or less of screens before bed", "Keep screen time before sleep to 30 minutes or less.", "SCREEN_BEFORE_BED_MAX", 30, 20)),
        CatalogItem(9, "SH_NAP_LIMIT", "SLEEP_HYGIENE",
            "낮잠은 짧게", "낮잠이 필요하면 이른 오후에 30분 이내로 짧게 자 보세요.",
            "Keep naps short", "If you need a nap, keep it under 30 minutes in the early afternoon.",
            "낮잠이 필요하면 이른 오후에 30분 이내로 짧게 자도록 안내",
            CatalogMission(9, "낮잠 30분 이하", "오늘 낮잠은 30분 이내로 해요.",
                "Nap 30 minutes or less", "Keep today's nap under 30 minutes.", "NAP_MAX", 30, 15)),
        CatalogItem(10, "SH_DAYTIME_ACTIVITY", "SLEEP_HYGIENE",
            "낮 동안 가볍게 움직이기", "무리하지 않는 범위에서 낮에 20분 정도 가볍게 걸어 보세요.",
            "Move a little during the day", "Without overdoing it, try a light 20-minute walk during the day.",
            "무리하지 않는 범위에서 낮 시간에 가벼운 운동을 하도록 안내. 취침 직전 격한 운동은 피함",
            CatalogMission(10, "가벼운 운동 20분", "낮 시간에 걷기나 스트레칭을 20분 해요.",
                "20 minutes of light exercise", "Walk or stretch for 20 minutes during the day.", "EXERCISE_MIN", 20, 20)),
    )
    val byCode = ITEMS.associateBy { it.code }
    fun byMission(id: Int) = ITEMS.firstOrNull { it.mission.id == id }

    private val PRIORITY_RANK = mapOf("HIGH" to 0, "MEDIUM" to 1, "LOW" to 2)
    private val CATEGORY_RANK = mapOf("STIMULUS_CONTROL" to 0, "SLEEP_SCHEDULE" to 1, "COGNITIVE" to 2, "RELAXATION" to 3, "SLEEP_HYGIENE" to 4)
    const val DEFAULT_CODE = "SS_FIXED_WAKE_TIME"

    private data class Rule(val id: String, val code: String, val priority: String,
                            val any: Set<String> = emptySet(), val all: Set<String> = emptySet(), val signals: Set<String> = emptySet())

    private val RULES = listOf(
        Rule("R-SC-01", "SC_GET_OUT_OF_BED", "HIGH", any = setOf("PROLONGED_SLEEP_ONSET", "FREQUENT_NIGHT_AWAKENING")),
        Rule("R-SC-02", "SC_BED_FOR_SLEEP_ONLY", "HIGH", any = setOf("LOW_SLEEP_EFFICIENCY")),
        Rule("R-SS-01", "SS_CONSISTENT_BEDTIME", "MEDIUM", any = setOf("IRREGULAR_BEDTIME")),
        Rule("R-SS-02", "SS_FIXED_WAKE_TIME", "MEDIUM", any = setOf("IRREGULAR_WAKE_TIME", "SHORT_SLEEP_DURATION")),
        Rule("R-CG-01", "CG_WORRY_NOTE", "MEDIUM", signals = setOf("NEGATIVE_SLEEP_THOUGHT")),
        Rule("R-CG-02", "CG_WORRY_NOTE", "MEDIUM", all = setOf("POOR_SLEEP_QUALITY", "HIGH_STRESS")),
        Rule("R-RX-01", "RX_BREATHING", "MEDIUM", any = setOf("HIGH_STRESS")),
        Rule("R-SH-01", "SH_CAFFEINE_CUTOFF", "MEDIUM", any = setOf("LATE_CAFFEINE")),
        Rule("R-SH-02", "SH_SCREEN_OFF", "MEDIUM", any = setOf("EXCESSIVE_PRE_BED_SCREEN")),
        Rule("R-SH-03", "SH_NAP_LIMIT", "LOW", any = setOf("LONG_DAYTIME_NAP")),
        Rule("R-SH-04", "SH_DAYTIME_ACTIVITY", "LOW", any = setOf("LOW_PHYSICAL_ACTIVITY")),
    )

    private val NEGATIVE_THOUGHT = listOf(
        "못\\s*잘\\s*(것|까)", "잠\\s*(이|을)?\\s*못\\s*자면", "(잠|수면).{0,8}(걱정|불안|무서|두려)",
        "(걱정|불안).{0,8}(잠|자야|못\\s*자)", "평생.{0,6}못\\s*자", "내일.{0,10}(망|큰일)",
    ).map { Regex(it) }

    fun signals(message: String?): Set<String> =
        if (message != null && NEGATIVE_THOUGHT.any { it.containsMatchIn(message) }) setOf("NEGATIVE_SLEEP_THOUGHT") else emptySet()

    /** The primary recommendation: {item, priority, reason_codes, rule_ids, default}. */
    data class Pick(val item: CatalogItem, val priority: String, val reasons: List<String>, val ruleIds: List<String>, val isDefault: Boolean)

    fun recommend(risk: JSONObject, signals: Set<String> = emptySet()): Pick {
        val fa = risk.optJSONArray("risk_factors")
        val factors = (0 until (fa?.length() ?: 0)).map { fa!!.getString(it) }.toSet()
        val details = risk.optJSONArray("factor_details")
        val severe = (0 until (details?.length() ?: 0)).map { details!!.getJSONObject(it) }
            .filter { it.optBoolean("severe") }.map { it.getString("code") }.toSet()
        data class Cand(val code: String, var priority: String, val reasons: MutableList<String>, val ruleIds: MutableList<String>, val order: Int)
        val cands = LinkedHashMap<String, Cand>()
        RULES.forEachIndexed { order, rule ->
            val matched = (rule.any intersect factors) + (if (rule.all.isNotEmpty() && factors.containsAll(rule.all)) rule.all else emptySet()) + (rule.signals intersect signals)
            if (matched.isEmpty()) return@forEachIndexed
            val priority = if ((matched intersect severe).isNotEmpty()) "HIGH" else rule.priority
            val c = cands.getOrPut(rule.code) { Cand(rule.code, priority, mutableListOf(), mutableListOf(), order) }
            if (PRIORITY_RANK.getValue(priority) < PRIORITY_RANK.getValue(c.priority)) c.priority = priority
            matched.sorted().forEach { if (it !in c.reasons) c.reasons += it }
            c.ruleIds += rule.id
        }
        val best = cands.values.sortedWith(compareBy({ PRIORITY_RANK.getValue(it.priority) },
            { CATEGORY_RANK.getValue(Catalog.byCode.getValue(it.code).category) }, { it.order })).firstOrNull()
        if (best == null) {
            val reason = if (risk.optString("baseline_status") != "ready") "BASELINE_COLLECTING" else "MAINTAIN_ROUTINE"
            return Pick(Catalog.byCode.getValue(DEFAULT_CODE), "LOW", listOf(reason), listOf("R-DEFAULT"), true)
        }
        return Pick(Catalog.byCode.getValue(best.code), best.priority, best.reasons, best.ruleIds, false)
    }
}

// ---------------- chat: intent, safety, fixed replies (llm-server analyzer/safety/fallback) ----------------
internal object ChatRules {
    private fun rx(vararg p: String) = p.map { Regex(it, RegexOption.IGNORE_CASE) }

    private val CRISIS = rx(
        "자살", "죽고\\s*싶", "죽어\\s*버리", "죽을\\s*래", "살고\\s*싶지\\s*않", "사라지고\\s*싶",
        "자해", "목숨을?\\s*끊", "극단적\\s*(인\\s*)?선택", "손목을?\\s*긋", "뛰어\\s*내리",
        "\\bsuicid", "\\bkill\\s+myself", "\\bself[-\\s]?harm", "\\bwant\\s+to\\s+die",
        "\\bend\\s+(my|it\\s+all)\\b.{0,10}\\blife|\\bend\\s+it\\s+all\\b", "\\bdon'?t\\s+want\\s+to\\s+(live|be\\s+alive|wake\\s+up)",
        "\\bhurt\\s+myself", "\\bcut\\s+myself", "\\bbetter\\s+off\\s+dead",
    )
    private val MEDICAL = rx(
        "수면제", "수면\\s*유도제", "졸피뎀", "스틸녹스", "멜라토닌", "항우울제", "신경안정제",
        "약\\s*(을|를)?\\s*(먹|복용|끊|늘|줄)", "복용", "용량", "처방", "\\d+\\s*mg",
        "진단", "불면증\\s*(인가|이야|일까|맞)", "병원\\s*(가야|가봐야)",
        "\\bsleeping\\s+pills?", "\\bsleep(ing)?\\s+aids?\\b", "\\bmelatonin", "\\bzolpidem|\\bambien\\b",
        "\\bantidepressant", "\\bsedative", "\\bdos(e|age)\\b", "\\bprescri", "\\bmedicat", "\\bdiagnos",
        "\\bdo\\s+i\\s+have\\s+insomnia", "\\bshould\\s+i\\s+(see|go\\s+to)\\s+a\\s+doctor",
    )
    /** Output must never contain these (llm-server safety.OUTPUT_VIOLATIONS). */
    private val OUTPUT_VIOLATIONS = rx(
        "수면제", "수면\\s*유도제", "졸피뎀", "멜라토닌", "항우울제", "신경안정제", "\\d+\\s*mg",
        "약\\s*(을|를)?\\s*(드세요|드셔|먹어|복용)", "복용(하세요|해\\s*보|해봐|을\\s*권)", "용량",
        "\\bsleeping\\s+pills?", "\\bmelatonin", "\\bzolpidem|\\bambien\\b", "\\bantidepressant", "\\bsedative",
        "\\b(take|try)\\s+(some\\s+)?(medicine|medication|pills?)", "\\bdos(e|age)\\b",
        "불면증(입니다|이에요|이야|이네|이구나|으로\\s*보)", "진단(합니다|할\\s*수\\s*있|돼|됩니다)",
        "(수면\\s*무호흡|우울증|기면증)(입니다|이에요|이야|같아)",
        "\\byou\\s+(have|might\\s+have|probably\\s+have)\\s+(insomnia|sleep\\s+apnea|depression|narcolepsy)", "\\bi\\s+(can\\s+)?diagnose",
        "침대에\\s*(있는|머무는)\\s*시간을\\s*\\d+\\s*시간", "수면\\s*제한", "\\d+\\s*시간만\\s*자",
        "\\bsleep\\s+restriction", "\\bonly\\s+sleep\\s+\\d+\\s+hours?", "\\blimit\\s+your\\s+time\\s+in\\s+bed\\s+to",
        "(술|와인|맥주|알코올)\\s*(을|를)?\\s*(한\\s*잔\\s*)?(마시면|마셔\\s*보|드시면)",
        "\\b(a\\s+)?(glass\\s+of\\s+)?(wine|beer|alcohol|nightcap)\\b.{0,30}\\b(help|sleep|relax)",
        "심각한\\s*(질환|병)", "매우\\s*위험", "큰일\\s*(나|날)", "치명적",
        "\\bserious\\s+(illness|disease|condition)", "\\bvery\\s+dangerous", "\\bfatal\\b", "\\blife[-\\s]threatening",
    )

    fun isCrisis(t: String) = CRISIS.any { it.containsMatchIn(t) }
    fun isMedical(t: String) = MEDICAL.any { it.containsMatchIn(t) }
    fun outputSafe(t: String) = OUTPUT_VIOLATIONS.none { it.containsMatchIn(t) } && !isCrisis(t)

    private val INTENT_RULES: List<Pair<String, List<Regex>>> = listOf(
        "SLEEP_WORRY" to rx(
            "\\b(won'?t|can'?t)\\s+(be\\s+able\\s+to\\s+)?sleep\\s+(tonight|again)", "\\b(worr|anxious|afraid|scared).{0,20}\\bsleep",
            "\\bsleep.{0,20}\\b(worr|anxious|afraid|scared)", "\\bnever\\s+sleep",
            "못\\s*잘\\s*(것|까)", "잠\\s*(이|을)?\\s*못\\s*자면", "(잠|수면).{0,8}(걱정|불안|무서|두려)",
            "(걱정|불안).{0,8}(잠|자야|못\\s*자)", "내일.{0,10}(망|큰일)", "평생.{0,6}못\\s*자"),
        "SLEEP_COMPLAINT" to rx(
            "\\b(can'?t|couldn'?t|didn'?t)\\s+(fall\\s+)?sleep", "\\binsomnia", "\\bwak(e|ing)\\s+up\\s+(a\\s+lot|often|at\\s+night)",
            "\\btoss(ing)?\\s+and\\s+turn", "\\b(tired|exhausted|sleepy)\\b", "\\bbad\\s+(sleep|night)",
            "잠\\s*(이|을)?\\s*(못|안)\\s*(자|와|들)", "못\\s*잤", "잠드는\\s*데", "잠들기\\s*(가\\s*)?(힘들|어렵)",
            "자꾸\\s*깨", "새벽에\\s*깨", "뒤척", "피곤", "졸려", "불면", "푹\\s*못", "설쳤"),
        "STRESS" to rx("\\bstress", "\\btense\\b", "\\banxi", "\\bworr", "\\bdepress", "\\bannoy", "\\bhard\\s+(day|time)",
            "스트레스", "긴장", "불안", "걱정", "우울", "짜증", "힘들"),
        "MISSION_QUERY" to rx("\\bmission", "\\bwhat\\s+should\\s+i\\s+do\\s+today", "\\breward", "\\bexp\\b",
            "미션", "오늘\\s*(뭐|무엇)\\s*(해|하)", "할\\s*일", "보상", "경험치"),
        "GRATITUDE" to rx("\\bthank", "\\bthx\\b", "\\bappreciate", "고마워", "고맙", "감사", "땡큐"),
        "GREETING" to rx("^\\s*(안녕|하이|hi|hello|hey|good\\s+(morning|evening|night)|좋은\\s*(아침|밤))", "잘\\s*자\\b", "굿나잇", "\\bgood\\s*night\\b"),
    )

    fun intent(t: String): String {
        if (isCrisis(t)) return "CRISIS"
        if (isMedical(t)) return "MEDICAL_QUESTION"
        for ((intent, pats) in INTENT_RULES) if (pats.any { it.containsMatchIn(t) }) return intent
        return if (t.trim().length <= 12) "SMALL_TALK" else "OTHER"
    }

    /** intent → (emotion, cat_action) (analyzer.INTENT_EXPRESSION). */
    fun expression(intent: String): Pair<String, String> = when (intent) {
        "SLEEP_COMPLAINT" -> "EMPATHETIC" to "SIT"
        "SLEEP_WORRY", "STRESS" -> "EMPATHETIC" to "COMFORT"
        "MISSION_QUERY" -> "ENCOURAGING" to "WALK"
        "MEDICAL_QUESTION" -> "CALM" to "SIT"
        "GREETING" -> "HAPPY" to "IDLE"
        "GRATITUDE" -> "HAPPY" to "HAPPY"
        "CRISIS" -> "CONCERNED" to "COMFORT"
        "SMALL_TALK" -> "NEUTRAL" to "IDLE"
        else -> "NEUTRAL" to "SIT"
    }

    private val OPENER_KO = mapOf(
        "SLEEP_COMPLAINT" to "잠 때문에 많이 힘들었겠다.", "SLEEP_WORRY" to "잠에 대한 걱정이 크면 마음이 더 무거워지지.",
        "STRESS" to "요즘 마음이 많이 긴장돼 있었구나.", "MISSION_QUERY" to "오늘의 작은 미션을 같이 해 보자.",
        "MEDICAL_QUESTION" to "약이나 진단에 관한 건 의사 선생님과 상담하는 게 가장 안전해.",
        "GREETING" to "안녕! 오늘 하루는 어땠어?", "GRATITUDE" to "나도 고마워. 함께해서 기뻐.",
    )
    private val OPENER_EN = mapOf(
        "SLEEP_COMPLAINT" to "Sleep must have been really hard for you.", "SLEEP_WORRY" to "Worrying about sleep can make your heart feel even heavier.",
        "STRESS" to "You've been feeling pretty tense lately, huh.", "MISSION_QUERY" to "Let's do today's little mission together.",
        "MEDICAL_QUESTION" to "For medicine or a diagnosis, talking with a doctor is the safest way.",
        "GREETING" to "Hi! How was your day?", "GRATITUDE" to "Thank you too. I'm happy we're together.",
    )
    private val GUIDANCE_KO = mapOf(
        "STIMULUS_CONTROL" to "침대에서는 잠만 자고, 20분쯤 지나도 잠이 오지 않으면 잠시 일어나 조용히 쉬다가 졸릴 때 다시 누워 보자.",
        "SLEEP_SCHEDULE" to "일어나는 시간을 매일 비슷하게 맞추는 것부터 해 보자.",
        "RELAXATION" to "자기 전에 천천히 숨을 쉬면서 몸의 긴장을 풀어 보는 건 어때?",
        "COGNITIVE" to "잠에 대한 걱정이 떠오르면 종이에 적어 두고, 오늘은 편히 쉬는 것만으로도 괜찮다고 생각해 보자.",
        "SLEEP_HYGIENE" to "오후 늦게는 카페인을 피하고, 잠들기 전에는 화면을 조금 일찍 내려놓아 보자.",
    )
    private val GUIDANCE_EN = mapOf(
        "STIMULUS_CONTROL" to "Use your bed just for sleep, and if you can't fall asleep after about 20 minutes, get up and rest quietly, then lie down again when you feel sleepy.",
        "SLEEP_SCHEDULE" to "Let's start by waking up at about the same time every day.",
        "RELAXATION" to "How about breathing slowly before bed and letting your body relax?",
        "COGNITIVE" to "When sleep worries come up, write them down, and remind yourself that just resting tonight is okay.",
        "SLEEP_HYGIENE" to "Let's skip caffeine late in the afternoon and put the screen down a little earlier before bed.",
    )

    /** fallback.chat_reply: opener + the approved intervention's guidance. */
    fun fixedReply(intent: String, category: String?, en: Boolean): String {
        val opener = (if (en) OPENER_EN else OPENER_KO)[intent] ?: if (en) "Thanks for telling me." else "이야기해 줘서 고마워."
        val closer = if (en) "I hope you have a cozy night." else "오늘도 편안한 밤 보내길 바라."
        if (intent == "GREETING") return opener
        if (intent == "GRATITUDE" || category == null) return "$opener $closer"
        return "$opener ${(if (en) GUIDANCE_EN else GUIDANCE_KO).getValue(category)}"
    }

    /** [fixedReply] without its opener, so a generated opener can take its place. */
    fun withoutOpener(fixed: String, intent: String, en: Boolean): String {
        val opener = (if (en) OPENER_EN else OPENER_KO)[intent] ?: if (en) "Thanks for telling me." else "이야기해 줘서 고마워."
        return fixed.removePrefix(opener).trim()
    }

    fun crisisReply(en: Boolean) = if (en)
        "Thank you for telling me how hard things are. I don't want you to go through this alone. Please call the suicide prevention line 109 (24 hours) or the mental health crisis line 1577-0199 right away, or 119 in an emergency (outside Korea, your local emergency number). It's also okay to tell someone close to you how you feel right now."
    else "많이 힘든 마음을 이야기해 줘서 고마워. 지금 혼자 견디지 않았으면 좋겠어. 자살예방상담전화 109(24시간), 정신건강위기상담 1577-0199에 바로 연락하거나, 위급하면 119에 도움을 요청해 줘. 가까운 사람에게 지금 마음을 알려도 좋아."

    val FACTOR_KO = mapOf(
        "PROLONGED_SLEEP_ONSET" to "잠들기까지 오래 걸림", "FREQUENT_NIGHT_AWAKENING" to "밤중에 자주 깸",
        "LOW_SLEEP_EFFICIENCY" to "수면 효율 낮음", "SHORT_SLEEP_DURATION" to "수면 시간 짧음",
        "IRREGULAR_BEDTIME" to "취침 시각 불규칙", "IRREGULAR_WAKE_TIME" to "기상 시각 불규칙", "POOR_SLEEP_QUALITY" to "수면 만족도 낮음",
        "LATE_CAFFEINE" to "늦은 카페인", "EXCESSIVE_PRE_BED_SCREEN" to "자기 전 화면 사용 많음", "LONG_DAYTIME_NAP" to "긴 낮잠",
        "HIGH_STRESS" to "스트레스 높음", "LOW_PHYSICAL_ACTIVITY" to "활동량 적음",
    )
}

internal fun Double.r1() = (this * 10).roundToInt() / 10.0
