package sk.poznamky.offline

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

object Reminder {
    const val CHANNEL = "note_reminders"

    fun schedule(context: Context, note: Note) {
        cancel(context, note.id)
        if (!note.reminderEnabled || note.done || note.reminderDate.isNullOrBlank()) return

        val dueDate = try {
            LocalDate.parse(note.reminderDate)
        } catch (_: Exception) {
            return
        }

        val targets = buildList {
            if (note.reminderTwoDaysBefore) {
                add(Triple(dueDate.minusDays(2), 1, "O 2 dni"))
            }
            add(Triple(dueDate.minusDays(1), 2, "Zajtra"))
            add(Triple(dueDate, 3, "Dnes"))
        }

        val now = System.currentTimeMillis()
        val zone = ZoneId.systemDefault()
        val alarm = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager

        targets.forEach { (date, slotOffset, label) ->
            val trigger = LocalDateTime.of(date, LocalTime.of(8, 0))
                .atZone(zone)
                .toInstant()
                .toEpochMilli()
            if (trigger > now) {
                val requestCode = requestCodeFor(note.id, slotOffset)
                val intent = Intent(context, ReminderReceiver::class.java)
                    .putExtra("id", note.id)
                    .putExtra("slot", slotOffset)
                    .putExtra("title", note.title)
                    .putExtra("label", label)

                val pi = PendingIntent.getBroadcast(
                    context,
                    requestCode,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                try {
                    if (Build.VERSION.SDK_INT >= 31 && alarm.canScheduleExactAlarms()) {
                        alarm.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, trigger, pi)
                    } else {
                        alarm.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, trigger, pi)
                    }
                } catch (_: SecurityException) {
                    alarm.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, trigger, pi)
                }
            }
        }
    }

    fun cancel(context: Context, id: Long) {
        val alarm = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        listOf(1, 2, 3).forEach { slotOffset ->
            val intent = Intent(context, ReminderReceiver::class.java)
            val pi = PendingIntent.getBroadcast(
                context,
                requestCodeFor(id, slotOffset),
                intent,
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
            )
            if (pi != null) {
                alarm.cancel(pi)
            }
        }
    }

    fun rescheduleAll(context: Context) {
        NoteStore(context).load().forEach { schedule(context, it) }
    }

    fun createChannel(context: Context) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "Pripomienky úloh", NotificationManager.IMPORTANCE_HIGH)
        )
    }

    private fun requestCodeFor(noteId: Long, slotOffset: Int): Int {
        val base = ((noteId % 100_000_000L).toInt()) * 10
        return base + slotOffset
    }
}

class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Reminder.createChannel(context)
        val title = intent.getStringExtra("title") ?: "Pripomienka"
        val label = intent.getStringExtra("label")
        val contentText = if (!label.isNullOrBlank()) "$label: $title" else title
        val notifId = (intent.getLongExtra("id", 1L).toInt() * 10) + intent.getIntExtra("slot", 0)

        val open = PendingIntent.getActivity(
            context,
            notifId,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(context, Reminder.CHANNEL)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Pripomienka úlohy")
            .setContentText(contentText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(contentText))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(open)
            .build()

        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(notifId, notification)
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Reminder.rescheduleAll(context)
    }
}
