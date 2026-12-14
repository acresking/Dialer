package il.dialer

import android.Manifest
import android.app.role.RoleManager
import android.content.ContentResolver
import android.content.Intent
import android.media.MediaPlayer
import android.os.Bundle
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.Phone as P
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.File
import java.text.DateFormat
import java.util.Date

class MainActivity : ComponentActivity() {
    private var initial by mutableStateOf("")
    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        initial = intent?.data?.schemeSpecificPart.orEmpty()
        setContent { MaterialTheme(colorScheme = if (androidx.compose.foundation.isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) { App(initial) } }
    }
    override fun onNewIntent(i: Intent) { super.onNewIntent(i); initial = i.data?.schemeSpecificPart.orEmpty() }
}

private val PERMS = arrayOf(
    Manifest.permission.READ_PHONE_STATE, Manifest.permission.CALL_PHONE, Manifest.permission.ANSWER_PHONE_CALLS,
    Manifest.permission.READ_CALL_LOG, Manifest.permission.WRITE_CALL_LOG, Manifest.permission.READ_CONTACTS,
    Manifest.permission.WRITE_CONTACTS, Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS, Manifest.permission.SEND_SMS)

@Composable
fun App(initial: String) {
    val ctx = LocalContext.current
    var tab by remember { mutableIntStateOf(0) }
    var granted by remember { mutableIntStateOf(0) }
    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted++ }
    val roleLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { granted++ }
    val rm = ctx.getSystemService(RoleManager::class.java)
    val isDefault = remember(granted) { rm.isRoleHeld(RoleManager.ROLE_DIALER) }
    LaunchedEffect(Unit) { permLauncher.launch(PERMS) }
    LaunchedEffect(initial) { if (initial.isNotEmpty()) tab = 0 }

    val tabs = listOf("מקלדת", "אחרונות", "אנשי קשר", "חסימות", "הקלטות")
    Scaffold(bottomBar = {
        NavigationBar { tabs.forEachIndexed { i, t ->
            NavigationBarItem(selected = tab == i, onClick = { tab = i }, icon = { Text(listOf("☎", "🕘", "👤", "⛔", "🎙")[i]) }, label = { Text(t, fontSize = 11.sp) })
        } }
    }) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            if (!isDefault) Card(Modifier.fillMaxWidth().padding(8.dp)) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("כדי לקבל שיחות, לחסום ספאם ולהקליט – הגדר כחייגן ברירת מחדל", Modifier.weight(1f))
                    Button(onClick = { roleLauncher.launch(rm.createRequestRoleIntent(RoleManager.ROLE_DIALER)) }) { Text("הגדר") }
                }
            }
            key(granted) {
                when (tab) {
                    0 -> KeypadTab(initial)
                    1 -> RecentsTab()
                    2 -> ContactsTab()
                    3 -> BlockTab()
                    else -> RecordingsTab()
                }
            }
        }
    }
}

@Composable
fun KeypadTab(init: String) {
    val c = LocalContext.current
    var num by remember(init) { mutableStateOf(init) }
    val name = remember(num) { if (num.length >= 3) Contacts.name(c, num) else null }
    val v = remember(num) { if (num.length >= 3) Spam.check(c, num) else null }
    Column(Modifier.fillMaxSize().padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(num.ifEmpty { " " }, fontSize = 34.sp)
        Text(name ?: " ")
        Text(v?.reason?.let { "⚠ $it" } ?: " ", color = Color(0xFFC62828))
        Spacer(Modifier.height(8.dp))
        listOf("123", "456", "789", "*0#").forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                row.forEach { ch -> OutlinedButton(onClick = { num += ch }, modifier = Modifier.padding(4.dp).size(76.dp)) { Text(ch.toString(), fontSize = 24.sp) } }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Button(onClick = { if (num.isNotEmpty()) placeCall(c, num) }, modifier = Modifier.height(56.dp)) { Text("חייג", fontSize = 20.sp) }
            OutlinedButton(onClick = { num = num.dropLast(1) }) { Text("⌫") }
            OutlinedButton(onClick = {
                c.startActivity(Intent(Intent.ACTION_INSERT, ContactsContract.Contacts.CONTENT_URI).putExtra(ContactsContract.Intents.Insert.PHONE, num))
            }) { Text("הוסף איש קשר") }
        }
    }
}

private data class LogRow(val number: String, val name: String?, val type: Int, val date: Long)

@Composable
fun RecentsTab() {
    val c = LocalContext.current
    var tick by remember { mutableIntStateOf(0) }
    var noteFor by remember { mutableStateOf<String?>(null) }
    var noteText by remember { mutableStateOf("") }
    noteFor?.let { n ->
        AlertDialog(onDismissRequest = { noteFor = null }, title = { Text("הערה למספר $n") },
            text = { OutlinedTextField(noteText, { noteText = it }) },
            confirmButton = { TextButton(onClick = { Store.setNote(c, n, noteText); noteFor = null; tick++ }) { Text("שמור") } })
    }
    val rows = remember(tick) {
        val out = mutableListOf<LogRow>()
        try {
            val q = android.os.Bundle().apply {
                putInt(ContentResolver.QUERY_ARG_LIMIT, 200)
                putStringArray(ContentResolver.QUERY_ARG_SORT_COLUMNS, arrayOf(CallLog.Calls.DATE))
                putInt(ContentResolver.QUERY_ARG_SORT_DIRECTION, ContentResolver.QUERY_SORT_DIRECTION_DESCENDING)
            }
            c.contentResolver.query(CallLog.Calls.CONTENT_URI, arrayOf(CallLog.Calls.NUMBER, CallLog.Calls.CACHED_NAME, CallLog.Calls.TYPE, CallLog.Calls.DATE), q, null)?.use {
                while (it.moveToNext()) out += LogRow(it.getString(0).orEmpty(), it.getString(1), it.getInt(2), it.getLong(3))
            }
        } catch (_: SecurityException) {}
        out
    }
    LazyColumn(Modifier.fillMaxSize()) {
        items(rows) { r ->
            val v = remember(r.number) { Spam.check(c, r.number) }
            Column(Modifier.fillMaxWidth().padding(10.dp)) {
                val kind = when (r.type) { CallLog.Calls.INCOMING_TYPE -> "↙ נכנסת"; CallLog.Calls.OUTGOING_TYPE -> "↗ יוצאת"
                    CallLog.Calls.MISSED_TYPE -> "✖ שלא נענתה"; CallLog.Calls.REJECTED_TYPE, CallLog.Calls.BLOCKED_TYPE -> "⛔ נדחתה/נחסמה"; else -> "" }
                Text(r.name ?: r.number.ifEmpty { "מספר חסוי" }, fontSize = 18.sp)
                Text("$kind · ${DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(r.date))}", fontSize = 12.sp)
                v.reason?.let { Text("⚠ $it", color = Color(0xFFC62828), fontSize = 12.sp) }
                Store.note(c, r.number).takeIf { it.isNotBlank() }?.let { Text("📝 $it", fontSize = 12.sp) }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    TextButton(onClick = { noteText = Store.note(c, r.number); noteFor = r.number }) { Text("הערה") }
                    TextButton(onClick = { placeCall(c, r.number) }) { Text("חייג") }
                    TextButton(onClick = { Store.add(c, "blocked", Store.norm(r.number)); tick++ }) { Text("חסום") }
                    TextButton(onClick = { Store.add(c, "spam", Store.norm(r.number)); tick++ }) { Text("דווח ספאם") }
                }
            }
            HorizontalDivider()
        }
    }
}

private data class Ct(val name: String, val num: String, val id: Long, var star: Boolean)

@Composable
fun ContactsTab() {
    val c = LocalContext.current
    var q by remember { mutableStateOf("") }
    var favOnly by remember { mutableStateOf(false) }
    var tick by remember { mutableIntStateOf(0) }
    val all = remember(tick) {
        val out = mutableListOf<Ct>()
        try {
            c.contentResolver.query(P.CONTENT_URI, arrayOf(P.DISPLAY_NAME, P.NUMBER, P.CONTACT_ID, ContactsContract.Contacts.STARRED), null, null, P.DISPLAY_NAME)
                ?.use { while (it.moveToNext()) out += Ct(it.getString(0).orEmpty(), it.getString(1).orEmpty(), it.getLong(2), it.getInt(3) == 1) }
        } catch (_: SecurityException) {}
        out
    }
    Column(Modifier.fillMaxSize().padding(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(q, { q = it }, Modifier.weight(1f), label = { Text("חיפוש") }, singleLine = true)
            TextButton(onClick = { c.startActivity(Intent(Intent.ACTION_INSERT, ContactsContract.Contacts.CONTENT_URI)) }) { Text("+ חדש") }
        }
        FilterChip(selected = favOnly, onClick = { favOnly = !favOnly }, label = { Text("★ מועדפים בלבד") })
        LazyColumn { items(all.filter { (!favOnly || it.star) && (q.isBlank() || it.name.contains(q, true) || it.num.contains(q)) }) { ct ->
            Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = {
                    try {
                        c.contentResolver.update(android.content.ContentUris.withAppendedId(ContactsContract.Contacts.CONTENT_URI, ct.id),
                            android.content.ContentValues().apply { put(ContactsContract.Contacts.STARRED, if (ct.star) 0 else 1) }, null, null)
                    } catch (_: Exception) {}
                    tick++
                }) { Text(if (ct.star) "★" else "☆", fontSize = 22.sp) }
                Column(Modifier.weight(1f)) { Text(ct.name, fontSize = 17.sp); Text(ct.num, fontSize = 12.sp) }
                Button(onClick = { placeCall(c, ct.num) }) { Text("חייג") }
            }
            HorizontalDivider()
        } }
    }
}

@Composable
fun BlockTab() {
    val c = LocalContext.current
    var tick by remember { mutableIntStateOf(0) }
    var num by remember { mutableStateOf("") }
    var pre by remember { mutableStateOf("") }
    var ok by remember { mutableStateOf("") }
    var url by remember { mutableStateOf(Store.str(c, "spamUrl")) }
    var status by remember { mutableStateOf("") }
    var qFrom by remember { mutableIntStateOf(Store.int(c, "quietFrom", 22)) }
    var qTo by remember { mutableIntStateOf(Store.int(c, "quietTo", 7)) }
    val phone = androidx.compose.foundation.text.KeyboardOptions(keyboardType = KeyboardType.Phone)
    @Composable fun sw(label: String, key: String, d: Boolean = false) {
        var on by remember { mutableStateOf(Store.flag(c, key, d)) }
        Row(verticalAlignment = Alignment.CenterVertically) { Text(label, Modifier.weight(1f)); Switch(on, { on = it; Store.setFlag(c, key, it) }) }
    }
    @Composable fun add(label: String, v: String, set: (String) -> Unit, key: String, btn: String) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(v, set, Modifier.weight(1f), label = { Text(label) }, singleLine = true, keyboardOptions = phone)
            TextButton(onClick = { Store.add(c, key, Store.norm(v)); set(""); tick++ }) { Text(btn) }
        }
    }
    val lists = remember(tick) { listOf("blocked" to "חסום: ", "prefixes" to "קידומת: ", "allowed" to "מותר: ").map { (k, t) -> Triple(k, t, Store.set(c, k).sorted()) } }
    val blockLog = remember(tick) { Store.blockLog(c) }
    LazyColumn(Modifier.fillMaxSize().padding(12.dp)) {
        item {
            Text("חסימה", fontSize = 18.sp)
            sw("חסום מספרים חסויים", "blockHidden")
            sw("חסום מספרים שאינם באנשי הקשר", "blockUnknown")
            sw("חסום אוטומטית ספאם/חשודים", "autoBlockSpam")
            sw("שעות שקט – רק מועדפים ורשימה לבנה מצלצלים", "quietOn")
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("משעה"); TextButton(onClick = { qFrom = (qFrom + 1) % 24; Store.setInt(c, "quietFrom", qFrom) }) { Text("%02d:00".format(qFrom)) }
                Text("עד"); TextButton(onClick = { qTo = (qTo + 1) % 24; Store.setInt(c, "quietTo", qTo) }) { Text("%02d:00".format(qTo)) }
            }
            Text("הקלטה", fontSize = 18.sp, modifier = Modifier.padding(top = 8.dp))
            sw("הקלט שיחות אוטומטית", "autoRecord")
            sw("עבור לרמקול בזמן הקלטה (מומלץ)", "autoSpeaker", true)
            sw("נסה הקלטה ישירה (רק במכשירים שתומכים)", "directRec")
            Text("רשימות", fontSize = 18.sp, modifier = Modifier.padding(top = 8.dp))
            add("מספר לחסימה", num, { num = it }, "blocked", "חסום")
            add("חסימת קידומת (למשל 077)", pre, { pre = it }, "prefixes", "הוסף")
            add("רשימה לבנה (תמיד מצלצל)", ok, { ok = it }, "allowed", "אשר")
            Text("ייבוא רשימת ספאם", fontSize = 18.sp, modifier = Modifier.padding(top = 8.dp))
            OutlinedTextField(url, { url = it }, Modifier.fillMaxWidth(), label = { Text("כתובת קובץ טקסט (מספר בכל שורה)") }, singleLine = true)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Button(onClick = { Store.setStr(c, "spamUrl", url); status = "מייבא…"; Spam.importList(c, url) { status = it; tick++ } }) { Text("עדכן עכשיו") }
                Text(status, Modifier.padding(start = 8.dp), fontSize = 12.sp)
            }
        }
        for ((k, title, list) in lists) {
            items(list) { n ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(title + n, Modifier.weight(1f)); TextButton(onClick = { Store.remove(c, k, n); tick++ }) { Text("הסר") }
                }
            }
        }
        item { Text("ספאם שדווח/יובא: ${remember(tick) { Store.set(c, "spam").size }} מספרים", Modifier.padding(top = 8.dp)) }
        item { Text("נחסמו לאחרונה", fontSize = 18.sp, modifier = Modifier.padding(top = 12.dp)) }
        items(blockLog) { l ->
            val (n, t, r) = l.split("|").let { Triple(it[0], it.getOrElse(1) { "0" }.toLongOrNull() ?: 0L, it.getOrElse(2) { "" }) }
            Text("$n · $r · ${DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(t))}", fontSize = 12.sp)
        }
    }
}

@Composable
fun RecordingsTab() {
    val c = LocalContext.current
    var tick by remember { mutableIntStateOf(0) }
    var playing by remember { mutableStateOf<String?>(null) }
    val mp = remember { mutableListOf<MediaPlayer>() }
    DisposableEffect(Unit) { onDispose { mp.forEach { it.release() } } }
    val files = remember(tick) { Recorder.dir(c).listFiles()?.sortedByDescending { it.lastModified() } ?: emptyList<File>() }
    if (files.isEmpty()) Text("אין הקלטות עדיין", Modifier.padding(16.dp))
    LazyColumn(Modifier.fillMaxSize()) { items(files) { f ->
        Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(f.name.removeSuffix(".m4a"), Modifier.weight(1f), fontSize = 13.sp)
            TextButton(onClick = {
                mp.forEach { it.release() }; mp.clear()
                if (playing == f.name) playing = null else {
                    playing = f.name
                    mp += MediaPlayer().apply { setDataSource(f.absolutePath); prepare(); start(); setOnCompletionListener { playing = null } }
                }
            }) { Text(if (playing == f.name) "עצור" else "נגן") }
            TextButton(onClick = {
                val u = androidx.core.content.FileProvider.getUriForFile(c, "il.dialer.files", f)
                c.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("audio/mp4").putExtra(Intent.EXTRA_STREAM, u)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "שתף הקלטה"))
            }) { Text("שתף") }
            TextButton(onClick = { f.delete(); tick++ }) { Text("מחק") }
        }
        HorizontalDivider()
    } }
}
