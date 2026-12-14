package il.dialer

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.telecom.Call
import android.telecom.CallAudioState
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

class InCallActivity : ComponentActivity() {
    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        setContent { MaterialTheme(colorScheme = if (androidx.compose.foundation.isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) { Screen { finish() } } }
    }
}

private fun stateText(s: Int) = when (s) {
    Call.STATE_RINGING -> "שיחה נכנסת"
    Call.STATE_DIALING, Call.STATE_CONNECTING -> "מחייג…"
    Call.STATE_ACTIVE -> "בשיחה"
    Call.STATE_HOLDING -> "בהמתנה"
    Call.STATE_DISCONNECTING, Call.STATE_DISCONNECTED -> "מסתיימת"
    else -> ""
}

@Composable
private fun Screen(onClose: () -> Unit) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val calls by CallManager.calls.collectAsState()
    val audio by CallManager.audio.collectAsState()
    val recording by Recorder.active.collectAsState()
    val recError by Recorder.error.collectAsState()
    var smsMenu by remember { mutableStateOf<CallInfo?>(null) }
    var keypad by remember { mutableStateOf(false) }
    val svc = CallManager.service
    LaunchedEffect(calls.isEmpty()) {
        if (calls.isEmpty()) { kotlinx.coroutines.delay(800); if (CallManager.calls.value.isEmpty()) onClose() }
    }
    val main = calls.firstOrNull { it.state == Call.STATE_ACTIVE } ?: calls.firstOrNull()

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp).statusBarsPadding()) {
        calls.forEach { c ->
            Card(Modifier.fillMaxWidth().padding(vertical = 6.dp).padding(start = if (c.isChild) 24.dp else 0.dp)) {
                Column(Modifier.padding(14.dp)) {
                    Text(if (c.isConference) "שיחת ועידה" else c.name ?: c.number.ifEmpty { "מספר חסוי" }, fontSize = 24.sp)
                    if (c.name != null) Text(c.number)
                    Text(stateText(c.state))
                    Store.note(ctx, c.number).takeIf { it.isNotBlank() }?.let { Text("📝 $it") }
                    c.verdict.reason?.let { Text("⚠ $it", color = Color(0xFFC62828)) }
                    Spacer(Modifier.height(8.dp))
                    FlowRow2 {
                        if (c.state == Call.STATE_RINGING) {
                            Button(onClick = { c.call.answer(0) }) { Text("ענה") }
                            OutlinedButton(onClick = { c.call.reject(false, null) }) { Text("דחה") }
                            OutlinedButton(onClick = { smsMenu = c }) { Text("דחה עם הודעה") }
                            OutlinedButton(onClick = {
                                Store.add(ctx, "blocked", Store.norm(c.number)); c.call.reject(false, null)
                            }) { Text("דחה וחסום") }
                            OutlinedButton(onClick = {
                                Store.add(ctx, "spam", Store.norm(c.number)); c.call.reject(false, null)
                            }) { Text("ספאם") }
                        } else {
                            Button(onClick = { c.call.disconnect() },
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFC62828))) { Text("נתק") }
                            if (c.canHold) {
                                if (c.state == Call.STATE_HOLDING) OutlinedButton(onClick = { c.call.unhold() }) { Text("חזור לשיחה") }
                                else OutlinedButton(onClick = { c.call.hold() }) { Text("המתנה") }
                            }
                            if (c.canMerge && !c.isChild) OutlinedButton(onClick = { CallManager.merge(c.call) }) { Text("מזג לועידה") }
                            if (c.canSplit) OutlinedButton(onClick = { c.call.splitFromConference() }) { Text("הפרד") }
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(12.dp))
        FlowRow2 {
            val muted = audio?.isMuted == true
            val speaker = audio?.route == CallAudioState.ROUTE_SPEAKER
            FilterChip(selected = muted, onClick = { svc?.setMuted(!muted) }, label = { Text("השתק") })
            FilterChip(selected = speaker, onClick = {
                svc?.setAudioRoute(if (speaker) CallAudioState.ROUTE_EARPIECE else CallAudioState.ROUTE_SPEAKER)
            }, label = { Text("רמקול") })
            FilterChip(selected = recording, onClick = {
                if (recording) CallManager.stopRec() else CallManager.startRec(main?.number.orEmpty())
            }, label = { Text(if (recording) "מקליט… (עצור)" else "הקלט") })
            FilterChip(selected = keypad, onClick = { keypad = !keypad }, label = { Text("מקלדת") })
            FilterChip(selected = false, onClick = {
                ctx.startActivity(Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }, label = { Text("הוסף שיחה") })
        }
        if (keypad && main != null) {
            listOf("123", "456", "789", "*0#").forEach { row ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    row.forEach { ch ->
                        OutlinedButton(onClick = {
                            main.call.playDtmfTone(ch)
                            Handler(Looper.getMainLooper()).postDelayed({ main.call.stopDtmfTone() }, 150)
                        }, modifier = Modifier.padding(4.dp)) { Text(ch.toString(), fontSize = 22.sp) }
                    }
                }
            }
        }
        if (recording) Text("● מקליט דרך המיקרופון (עובר אוטומטית לרמקול). הקלט רק בהסכמת הצד השני.", fontSize = 12.sp)
        recError?.let { Text(it, color = Color(0xFFC62828), fontSize = 13.sp) }
        smsMenu?.let { c ->
            AlertDialog(onDismissRequest = { smsMenu = null }, confirmButton = {}, title = { Text("דחה עם הודעה") }, text = {
                Column { listOf("אני לא יכול לדבר כרגע, אחזור אליך.", "אני בפגישה, אחזור אליך בהקדם.", "אפשר לשלוח הודעה במקום?").forEach { m ->
                    TextButton(onClick = { c.call.reject(true, m); smsMenu = null }) { Text(m) }
                } }
            })
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FlowRow2(content: @Composable () -> Unit) =
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) { content() }
