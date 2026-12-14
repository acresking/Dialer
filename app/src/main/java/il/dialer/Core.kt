package il.dialer

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.provider.ContactsContract
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** הגדרות ורשימות (חסומים, ספאם שדווח, קידומות) – נשמרות מקומית בטלפון. */
object Store {
    private fun p(c: Context) = c.getSharedPreferences("dialer", Context.MODE_PRIVATE)

    fun norm(n: String?): String {
        val d = n.orEmpty().filter { it.isDigit() || it == '+' }
        return when {
            d.startsWith("+972") -> "0" + d.drop(4)
            d.startsWith("00972") -> "0" + d.drop(5)
            d.startsWith("972") && d.length > 9 -> "0" + d.drop(3)
            else -> d
        }
    }

    fun set(c: Context, k: String): Set<String> = p(c).getStringSet(k, emptySet())!!.toSet()
    fun add(c: Context, k: String, v: String) { if (v.isNotBlank()) p(c).edit().putStringSet(k, set(c, k) + v).apply() }
    fun remove(c: Context, k: String, v: String) = p(c).edit().putStringSet(k, set(c, k) - v).apply()
    fun addAll(c: Context, k: String, v: Collection<String>) = p(c).edit().putStringSet(k, set(c, k) + v).apply()
    fun str(c: Context, k: String, d: String = "") = p(c).getString(k, d) ?: d
    fun setStr(c: Context, k: String, v: String) = p(c).edit().putString(k, v).apply()
    fun int(c: Context, k: String, d: Int) = p(c).getInt(k, d)
    fun setInt(c: Context, k: String, v: Int) = p(c).edit().putInt(k, v).apply()
    fun note(c: Context, n: String) = str(c, "note_" + norm(n))
    fun setNote(c: Context, n: String, v: String) = setStr(c, "note_" + norm(n), v)
    /** יומן חסימות: שורה = מספר|זמן|סיבה, החדש ראשון, עד 100 שורות */
    fun logBlock(c: Context, n: String, reason: String) {
        val line = "${n.ifEmpty { "חסוי" }}|${System.currentTimeMillis()}|$reason"
        setStr(c, "blockLog", (listOf(line) + blockLog(c)).take(100).joinToString("\n"))
    }
    fun blockLog(c: Context) = str(c, "blockLog").split("\n").filter { it.isNotBlank() }
    fun flag(c: Context, k: String, d: Boolean = false) = p(c).getBoolean(k, d)
    fun setFlag(c: Context, k: String, v: Boolean) = p(c).edit().putBoolean(k, v).apply()
}

data class Verdict(val block: Boolean, val spam: Boolean, val reason: String?)

object Contacts {
    fun name(c: Context, number: String): String? {
        if (number.isBlank() ||
            c.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return null
        return try {
            val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number))
            c.contentResolver.query(uri, arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null }
        } catch (e: Exception) { null }
    }
}

object Fav {
    fun isStarred(c: Context, number: String): Boolean {
        if (number.isBlank() || c.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return false
        return try {
            val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number))
            c.contentResolver.query(uri, arrayOf(ContactsContract.Contacts.STARRED), null, null, null)
                ?.use { it.moveToFirst() && it.getInt(0) == 1 } ?: false
        } catch (e: Exception) { false }
    }
}

/** זיהוי ספאם וחסימה. הכללים: רשימות המשתמש + היוריסטיקות פשוטות (לא מאגר ספאם מקוון). */
object Spam {
    fun inQuietHours(c: Context): Boolean {
        val h = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
        val a = Store.int(c, "quietFrom", 22); val b = Store.int(c, "quietTo", 7)
        return if (a <= b) h in a until b else h >= a || h < b
    }

    /** מייבא רשימת ספאם מכתובת שהמשתמש בחר (קובץ טקסט, מספר בכל שורה). */
    fun importList(c: Context, url: String, done: (String) -> Unit) {
        Thread {
            val msg = try {
                val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
                conn.connectTimeout = 10000; conn.readTimeout = 15000
                val nums = conn.inputStream.bufferedReader().useLines { ls ->
                    ls.map { Store.norm(it.substringBefore(',').trim()) }.filter { it.length >= 5 }.take(200000).toList() }
                Store.addAll(c, "spam", nums)
                "יובאו ${nums.size} מספרים"
            } catch (e: Exception) { "הייבוא נכשל: ${e.message}" }
            android.os.Handler(android.os.Looper.getMainLooper()).post { done(msg) }
        }.start()
    }

    fun check(c: Context, raw: String?): Verdict {
        val n = Store.norm(raw)
        if (n.isEmpty()) return Verdict(Store.flag(c, "blockHidden"), false, "מספר חסוי")
        if (n in Store.set(c, "allowed")) return Verdict(false, false, null)
        if (Store.flag(c, "quietOn") && inQuietHours(c) && !Fav.isStarred(c, raw.orEmpty()))
            return Verdict(true, false, "שעות שקט (רק מועדפים)")
        if (n in Store.set(c, "blocked")) return Verdict(true, false, "ברשימת החסומים")
        Store.set(c, "prefixes").firstOrNull { n.startsWith(it) }?.let { return Verdict(true, false, "קידומת חסומה $it") }
        val known = Contacts.name(c, raw.orEmpty()) != null
        if (n in Store.set(c, "spam")) return Verdict(Store.flag(c, "autoBlockSpam"), true, "דווח כספאם")
        if (Store.flag(c, "blockUnknown") && !known) return Verdict(true, false, "מספר לא מוכר")
        if (!known) {
            val h = when {
                n.startsWith("+") -> "שיחה מחו״ל"
                n.length in 1..5 && !n.startsWith("*") -> "מספר קצר"
                n.matches(Regex("0(7[2-7])\\d{7}")) -> "קו VoIP (לרוב שיווק)"
                n.length >= 7 && n.toSet().size <= 2 -> "מספר חוזר חשוד"
                else -> null
            }
            if (h != null) return Verdict(Store.flag(c, "autoBlockSpam"), true, "חשוד: $h")
        }
        return Verdict(false, false, null)
    }
}

/**
 * הקלטת שיחות. אנדרואיד חוסם לאפליקציות רגילות לקלוט את קול הצד השני ישירות,
 * ולכן ההקלטה היא דרך המיקרופון (עם מעבר אוטומטי לרמקול). ההקלטה רצה כשירות חזית (נדרש מאנדרואיד 11+).
 */
object Recorder {
    val active = MutableStateFlow(false)
    val error = MutableStateFlow<String?>(null)
    private var rec: MediaRecorder? = null

    fun dir(c: Context) = File(c.getExternalFilesDir(null), "recordings").apply { mkdirs() }

    /** מופעל מבחוץ: מתחיל את שירות החזית שמבצע את ההקלטה. */
    fun start(c: Context, tag: String) {
        if (active.value) return
        if (c.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            error.value = "חסרה הרשאת מיקרופון"; return
        }
        error.value = null
        try { c.startForegroundService(android.content.Intent(c, RecorderService::class.java).putExtra("tag", tag)) }
        catch (e: Exception) { error.value = "לא ניתן להתחיל הקלטה ברקע – פתח את מסך השיחה ונסה שוב" }
    }

    fun stop(c: Context) { end(); c.stopService(android.content.Intent(c, RecorderService::class.java)) }

    /** נקרא מתוך השירות. */
    internal fun begin(c: Context, tag: String): Boolean {
        if (rec != null) return true
        val name = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date()) + "_" + Store.norm(tag).ifEmpty { "unknown" } + ".m4a"
        val f = File(dir(c), name)
        val sources = buildList {
            if (Store.flag(c, "directRec")) add(MediaRecorder.AudioSource.VOICE_CALL)
            add(MediaRecorder.AudioSource.VOICE_RECOGNITION); add(MediaRecorder.AudioSource.MIC)
        }
        for (src in sources) {
            val r = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(c) else @Suppress("DEPRECATION") MediaRecorder()
            try {
                r.setAudioSource(src)
                r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                r.setAudioEncodingBitRate(96000); r.setAudioSamplingRate(44100)
                r.setOutputFile(f.absolutePath)
                r.prepare(); r.start()
                rec = r; active.value = true; return true
            } catch (e: Exception) { try { r.release() } catch (_: Exception) {}; f.delete() }
        }
        error.value = "ההקלטה נכשלה – ייתכן שהמיקרופון תפוס על ידי המערכת"
        return false
    }

    internal fun end() {
        rec?.let { try { it.stop() } catch (_: Exception) {}; it.release() }
        rec = null; active.value = false
    }
}

class RecorderService : android.app.Service() {
    override fun onBind(i: android.content.Intent?): android.os.IBinder? = null
    override fun onStartCommand(i: android.content.Intent?, f: Int, id: Int): Int {
        val nm = getSystemService(android.app.NotificationManager::class.java)
        nm.createNotificationChannel(android.app.NotificationChannel("rec", "הקלטה", android.app.NotificationManager.IMPORTANCE_LOW))
        val n = android.app.Notification.Builder(this, "rec").setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("מקליט שיחה").setOngoing(true).build()
        try {
            startForeground(2, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } catch (e: Exception) { Recorder.error.value = "המערכת לא אפשרה הקלטה ברקע"; stopSelf(); return START_NOT_STICKY }
        if (!Recorder.begin(this, i?.getStringExtra("tag").orEmpty())) stopSelf()
        return START_NOT_STICKY
    }
    override fun onDestroy() { Recorder.end(); super.onDestroy() }
}
