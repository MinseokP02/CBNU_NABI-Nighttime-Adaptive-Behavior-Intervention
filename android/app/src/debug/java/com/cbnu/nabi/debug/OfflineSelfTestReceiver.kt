package com.cbnu.nabi.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.cbnu.nabi.data.ApiClient
import com.cbnu.nabi.data.Prefs
import com.cbnu.nabi.data.local.LocalBackend
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * DEBUG ONLY. Runs the on-device fallback (data/local) end to end with the server off and logs
 * each answer under the tag NabiSelfTest. Uses its own throwaway account and puts the current
 * login back afterwards:
 *
 *     adb shell am broadcast -n com.cbnu.nabi/.debug.OfflineSelfTestReceiver [--es message "잠이 안 와|안녕"]
 *     adb logcat -s NabiSelfTest
 */
class OfflineSelfTestReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        val message = intent.getStringExtra("message") ?: "요즘 잠드는 데 너무 오래 걸려서 힘들어"
        Thread {
            val prefs = Prefs(context)
            val saved = Triple(prefs.token, prefs.email, prefs.conversationId)
            try { run(context, prefs, message) } catch (t: Throwable) { log("FAILED: $t") }
            finally {
                prefs.token = saved.first; prefs.email = saved.second; prefs.conversationId = saved.third
                pending.finish()
            }
        }.start()
    }

    private fun run(context: Context, prefs: Prefs, message: String) {
        val api = ApiClient(prefs)
        val email = "selftest${System.currentTimeMillis()}@device.local"
        api.register(email, "selftest-pass-1", 15, "나비")
        api.login(email, "selftest-pass-1")
        log("login token local=${prefs.token?.startsWith(LocalBackend.LOCAL_TOKEN_PREFIX)}  health=${api.health()}")
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        for (i in 0 until 14) {
            val night = today.minusDays((14 - i).toLong())
            val late = i >= 9 // last 5 nights: long sleep onset and night waking
            val bed = ZonedDateTime.of(night, LocalTime.of(23, 0), zone).plusMinutes((i % 3 * 10).toLong())
            val wake = ZonedDateTime.of(night.plusDays(1), LocalTime.of(7, 0), zone)
            api.createSleepRecord(bed, if (late) 55 else 15, if (late) 45 else 10, wake, wake.plusMinutes(10), if (late) 2 else 4)
            api.createBehaviorRecord(night, caffeineAfterCutoff = late, screenBeforeBedMin = 30, napDurationMin = 0,
                exerciseDurationMin = 30, stressLevel = if (late) 4 else 2)
        }
        log("state=${api.userState()}")
        log("risk=${api.risk()}")
        log("recommendation=${api.recommendation(includeExplanation = true)}")
        val missions = api.activeMissions()
        log("missions=$missions")
        log("cat=${api.catState()}")
        log("trends=${api.trends().metrics.map { "${it.metric}:${it.points.size}pts/${it.latestStatus}" }}")
        for (m in message.split('|')) {
            val t0 = System.currentTimeMillis()
            log("chat[$m] -> ${api.sendChat(m).let { "${it.source}/${it.action}: ${it.reply}" }} (${System.currentTimeMillis() - t0} ms)")
        }
        log("crisis=${api.sendChat("죽고 싶어").let { it.safetyStatus + " / " + it.action }}")
        log("history=${api.chatHistory().size} messages")
        missions.firstOrNull()?.let { m ->
            log("complete=" + runCatching { api.completeMission(m.missionId) }.fold({ it.toString() }, { "error: ${it.message}" }))
        }
        log("DONE")
    }

    private fun log(s: String) { s.chunked(3500).forEach { Log.i("NabiSelfTest", it) } }
}
