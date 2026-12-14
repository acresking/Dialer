package il.dialer

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.telecom.Call
import android.telecom.CallAudioState
import android.telecom.CallScreeningService
import android.telecom.InCallService
import android.telecom.TelecomManager
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.flow.MutableStateFlow

data class CallInfo(
    val call: Call, val number: String, val name: String?, val state: Int, val verdict: Verdict,
    val isConference: Boolean, val isChild: Boolean, val canMerge: Boolean, val canSplit: Boolean,
    val canHold: Boolean, val connectTime: Long
)

fun placeCall(c: Context, number: String) {
    val tm = c.getSystemService(TelecomManager::class.java)
    try { tm.placeCall(Uri.fromParts("tel", number, null), Bundle()) } catch (_: SecurityException) {}
}

object CallManager {
    val calls = MutableStateFlow<List<CallInfo>>(emptyList())
    val audio = MutableStateFlow<CallAudioState?>(null)
    var service: CallService? = null
    private var ctx: Context? = null
    private val live = mutableListOf<Call>()
    private val verdicts = HashMap<String, Verdict>()
    private val names = HashMap<String, String?>()

    private val cb = object : Call.Callback() {
        override fun onStateChanged(call: Call, state: Int) = refresh()
        override fun onDetailsChanged(call: Call, details: Call.Details) = refresh()
        override fun onChildrenChanged(call: Call, children: MutableList<Call>) = refresh()
        override fun onParentChanged(call: Call, parent: Call?) = refresh()
        override fun onConferenceableCallsChanged(call: Call, calls: MutableList<Call>) = refresh()
    }

    fun add(c: Context, call: Call) { ctx = c.applicationContext; live.add(call); call.registerCallback(cb); refresh() }
    fun remove(call: Call) { call.unregisterCallback(cb); live.remove(call); refresh() }

    fun refresh() {
        val c = ctx ?: return
        calls.value = live.map { call ->
            val d = call.details
            val num = d.handle?.schemeSpecificPart.orEmpty()
            val conf = d.hasProperty(Call.Details.PROPERTY_CONFERENCE)
            val name = if (conf) null else names.getOrPut(num) { Contacts.name(c, num) }
            val v = if (conf) Verdict(false, false, null) else verdicts.getOrPut(num) { Spam.check(c, num) }
            CallInfo(call, num, name ?: d.callerDisplayName?.takeIf { it.isNotBlank() }, call.state, v, conf,
                call.parent != null,
                d.can(Call.Details.CAPABILITY_MERGE_CONFERENCE) || call.conferenceableCalls.isNotEmpty(),
                d.can(Call.Details.CAPABILITY_SEPARATE_FROM_CONFERENCE),
                d.can(Call.Details.CAPABILITY_HOLD), d.connectTimeMillis)
        }
        if (live.isEmpty()) { stopRec(); autoTried = false }
        else if (!autoTried && Store.flag(c, "autoRecord") && live.any { it.state == Call.STATE_ACTIVE }) {
            autoTried = true
            startRec(calls.value.firstOrNull { it.state == Call.STATE_ACTIVE }?.number.orEmpty())
        }
    }

    private var autoTried = false
    private var prevRoute: Int? = null

    /** מתחיל הקלטה, ואם ההגדרה פעילה עובר לרמקול כדי שהמיקרופון ישמע את הצד השני. */
    fun startRec(tag: String) {
        val c = ctx ?: return
        if (Store.flag(c, "autoSpeaker", true)) {
            val a = audio.value
            if (a != null && a.route != CallAudioState.ROUTE_SPEAKER) {
                prevRoute = a.route; service?.setAudioRoute(CallAudioState.ROUTE_SPEAKER)
            }
        }
        Recorder.start(c, tag)
    }

    fun stopRec() {
        val c = ctx ?: return
        if (Recorder.active.value) Recorder.stop(c)
        prevRoute?.let { service?.setAudioRoute(it) }; prevRoute = null
    }

    fun merge(call: Call) {
        if (call.details.can(Call.Details.CAPABILITY_MERGE_CONFERENCE)) call.mergeConference()
        else call.conferenceableCalls.firstOrNull()?.let { call.conference(it) }
    }
}

/** מקבל ומנהל שיחות (נכנסות/יוצאות, ועידה, המתנה). */
class CallService : InCallService() {
    override fun onCreate() { super.onCreate(); CallManager.service = this }
    override fun onDestroy() { CallManager.service = null; super.onDestroy() }

    override fun onCallAdded(call: Call) {
        CallManager.add(this, call)
        val open = Intent(this, InCallActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (call.state == Call.STATE_RINGING) {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel("calls", "שיחות נכנסות", NotificationManager.IMPORTANCE_HIGH).apply { setSound(null, null) })
            val pi = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val num = call.details.handle?.schemeSpecificPart.orEmpty()
            val who = Contacts.name(this, num) ?: num.ifEmpty { "מספר חסוי" }
            nm.notify(1, NotificationCompat.Builder(this, "calls").setSmallIcon(android.R.drawable.sym_call_incoming)
                .setContentTitle("שיחה נכנסת").setContentText(who).setCategory(NotificationCompat.CATEGORY_CALL)
                .setPriority(NotificationCompat.PRIORITY_MAX).setOngoing(true)
                .setContentIntent(pi).setFullScreenIntent(pi, true).build())
        }
        try { startActivity(open) } catch (_: Exception) {}
    }

    override fun onCallRemoved(call: Call) {
        CallManager.remove(call)
        getSystemService(NotificationManager::class.java).cancel(1)
    }

    override fun onCallAudioStateChanged(audioState: CallAudioState) { CallManager.audio.value = audioState }
}

/** חסימת שיחות נכנסות לפי החוקים לפני שהטלפון בכלל מצלצל. */
class ScreeningService : CallScreeningService() {
    override fun onScreenCall(details: Call.Details) {
        val b = CallResponse.Builder()
        if (details.callDirection == Call.Details.DIRECTION_INCOMING) {
            val v = Spam.check(this, details.handle?.schemeSpecificPart)
            if (v.block) { Store.logBlock(this, details.handle?.schemeSpecificPart.orEmpty(), v.reason.orEmpty())
                b.setDisallowCall(true).setRejectCall(true).setSkipNotification(false) }
        }
        respondToCall(details, b.build())
    }
}
