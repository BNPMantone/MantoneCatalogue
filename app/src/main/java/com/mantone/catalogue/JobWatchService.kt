package com.mantone.catalogue

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.MetadataChanges

// Foreground service: keeps the live connection open so job notifications arrive even when the app is minimized or closed.
class JobWatchService : Service() {
    private val regs = mutableListOf<ListenerRegistration>()
    private var roles = listOf<String>()
    private var jobs = listOf<M>()
    @Volatile private var stopped = false

    // Ends the service AND removes its notification (nothing may re-post it afterwards)
    private fun shutdown() {
        stopped = true
        regs.forEach { it.remove() }; regs.clear()
        stopForeground(STOP_FOREGROUND_REMOVE)
        getSystemService(NotificationManager::class.java).cancel(77)
        stopSelf()
    }

    override fun onBind(i: Intent?): IBinder? = null

    // Ongoing + delete-intent: if the user swipes it away, Android calls us back and we post it again.
    private fun watchNotif(): Notification {
        val del = PendingIntent.getForegroundService(this, 7, Intent(this, JobWatchService::class.java).setAction("RESHOW"), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this, "watch").setSmallIcon(R.drawable.ic_bell).setContentTitle("Mantone Catalogue")
            .setContentText("Watching for new jobs").setOngoing(true).setOnlyAlertOnce(true).setDeleteIntent(del).build()
    }
    private fun repost() { if (!stopped) getSystemService(NotificationManager::class.java).notify(77, watchNotif()) }

    override fun onStartCommand(i: Intent?, flags: Int, startId: Int): Int {
        getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel("watch", "Background sync", NotificationManager.IMPORTANCE_LOW))
        startForeground(77, watchNotif(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        if ((getSharedPreferences("s", MODE_PRIVATE).getString("u", "") ?: "").isEmpty() || FirebaseAuth.getInstance().currentUser == null) { shutdown(); return START_NOT_STICKY }
        if (i?.action != "RESHOW") begin()
        return START_STICKY
    }

    private fun begin() {
        regs.forEach { it.remove() }; regs.clear()
        val uid = getSharedPreferences("s", MODE_PRIVATE).getString("u", "") ?: ""
        if (uid.isEmpty() || FirebaseAuth.getInstance().currentUser == null) { shutdown(); return }
        regs += db.collection("users").document(uid).addSnapshotListener(MetadataChanges.INCLUDE) { s, e ->
            if (e != null && e.code == FirebaseFirestoreException.Code.PERMISSION_DENIED) { getSharedPreferences("s", MODE_PRIVATE).edit().clear().apply(); shutdown(); return@addSnapshotListener }
            if (s == null) return@addSnapshotListener
            if (s.exists()) {
                val sp = getSharedPreferences("s", MODE_PRIVATE); val ds = s.getString("sessionId"); val mine = sp.getString("sid", "") ?: ""
                if (ds != null && mine.isNotEmpty() && ds != mine) { sp.edit().clear().apply(); FirebaseAuth.getInstance().signOut(); shutdown(); return@addSnapshotListener }   // signed in on another device
                roles = rolesOf(s.data ?: mapOf()); check()
            }
            else if (!s.metadata.isFromCache) { getSharedPreferences("s", MODE_PRIVATE).edit().clear().apply(); shutdown() }   // account deleted
        }
        regs += db.collection("jobs").addSnapshotListener { s, _ ->
            if (s != null) { jobs = s.documents.map { (it.data ?: mapOf()) + ("_id" to it.id) }; check() }
        }
    }

    // Notify once per event (new job step, job put on hold, job cancelled); remembered on the device so nothing repeats.
    private fun check() {
        if (stopped) return
        repost()   // keep the "Watching" notification visible
        if (roles.isEmpty()) return
        val who = getSharedPreferences("s", MODE_PRIVATE).getString("n", "") ?: ""
        val store = getSharedPreferences("notified", MODE_PRIVATE)
        val k = "nt_$who"
        val done = (store.getStringSet(k, null) ?: setOf()).toMutableSet()
        val key = { j: M -> j.s("id") + ":" + j.n("cur") }
        val fresh = jobs.filter { mine(roles, it) && !it.b("hold") && key(it) !in done }
        if (fresh.size > 3) notifyUser(this, 1, "Jobs waiting", "You have ${fresh.size} new jobs waiting for you")
        else fresh.forEach { notifyUser(this, key(it).hashCode(), (if (urgent(it)) "Urgent job: " else "New job: ") + curProc(it), "#${it.s("id")} ${it.s("jobName")} — ${it.s("client")}") }
        done.addAll(fresh.map(key))
        // a job I am working on was put on hold / cancelled
        jobs.filter { working(roles, it) && !it.b("cancelled") && it.b("hold") && "H:${it.s("id")}:${it.n("holdAt")}" !in done }.forEach {
            notifyUser(this, ("H" + it.s("id")).hashCode(), "Job on hold", "#${it.s("id")} ${it.s("jobName")} is ON HOLD")
            done.add("H:${it.s("id")}:${it.n("holdAt")}")
        }
        jobs.filter { working(roles, it) && it.b("cancelled") && "C:${it.s("id")}" !in done }.forEach {
            notifyUser(this, ("C" + it.s("id")).hashCode(), "Job cancelled", "#${it.s("id")} ${it.s("jobName")} was cancelled")
            done.add("C:${it.s("id")}")
        }
        jobs.filter { j -> working(roles, j) && !j.b("cancelled") && j.n("qtyChangeAt") > 0 && j.n("qtyChangeAt") >= (stepsOf(j).getOrNull(j.n("cur").toInt())?.n("at") ?: 0L) && "Q:${j.s("id")}:${j.n("qtyChangeAt")}" !in done }.forEach {
            notifyUser(this, ("Q" + it.s("id")).hashCode(), "Quantity changed — #${it.s("id")} ${it.s("jobName")}", it.s("qtyChange"))
            done.add("Q:${it.s("id")}:${it.n("qtyChangeAt")}")
        }
        // Movement role: alert after EVERY completed step of any job (counted from the moment this user first started watching)
        if ("Movement" in roles) {
            val mvKey = "mv_$who"
            val since = store.getLong(mvKey, 0L).let { v -> if (v > 0L) v else now().also { store.edit().putLong(mvKey, it).apply() } }
            val steps = jobs.filter { !it.b("cancelled") }.flatMap { j -> stepsOf(j).withIndex().filter { it.value.n("done") >= since && it.value.s("proc") != "Delivery" }.map { Triple(j, it.index, it.value) } }
                .filter { "M:${it.first.s("id")}:${it.second}" !in done }.sortedBy { it.third.n("done") }
            if (steps.size > 3) notifyUser(this, 2, "Steps completed", "${steps.size} steps were completed. Open the app to see each job's status.")
            else steps.forEach { (j, i, st) ->
                val next = stepsOf(j).getOrNull(i + 1)?.s("proc")
                notifyUser(this, ("M" + j.s("id") + i).hashCode(), (if (urgent(j)) "URGENT • " else "") + "${st.s("proc")} Completed — #${j.s("id")} ${j.s("jobName")}",
                    "Client: ${j.s("client")}\n${designTxt(j)}Qty ${j.n("qty")}${photosTxt(j)}" + optsOf(j).let { if (it.isNotEmpty()) "\n$it" else "" } +
                        "\nCompleted by ${st.s("by")} • ${ts(st.n("done"))}\n" + (if (next != null) "Next: $next" else "Job delivered"))
            }
            steps.forEach { done.add("M:${it.first.s("id")}:${it.second}") }
            val dl = jobs.filter { !it.b("cancelled") }.flatMap { j -> deliveriesOf(j).withIndex().filter { it.value.n("done") >= since }.map { Triple(j, it.index, it.value) } }
                .filter { "D:${it.first.s("id")}:${it.second}" !in done }.sortedBy { it.third.n("done") }
            if (dl.size > 3) notifyUser(this, 3, "Deliveries made", "${dl.size} deliveries were made. Open the app for details.")
            else dl.forEach { (j, _, e) ->
                notifyUser(this, ("D" + j.s("id") + e.n("done")).hashCode(), "Delivery: ${e.n("qty")} delivered — #${j.s("id")} ${j.s("jobName")}",
                    "Client: ${j.s("client")}\nDelivered ${j.n("delivered")} of ${j.n("qty")} • Remaining ${j.n("qty") - j.n("delivered")}\nDelivered by ${e.s("by")} • ${ts(e.n("done"))}")
            }
            dl.forEach { done.add("D:${it.first.s("id")}:${it.second}") }
        }
        store.edit().putStringSet(k, done).apply()
        repost()   // job alerts must not push it out of the tray
    }

    override fun onDestroy() { stopped = true; regs.forEach { it.remove() }; getSystemService(NotificationManager::class.java).cancel(77); super.onDestroy() }
}
