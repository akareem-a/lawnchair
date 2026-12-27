package app.lawnchair.smartspace.provider

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.graphics.drawable.Icon
import android.os.Handler
import android.os.Looper
import android.provider.CalendarContract
import android.text.format.DateFormat
import android.util.Log
import androidx.core.content.ContextCompat
import app.lawnchair.BlankActivity
import app.lawnchair.preferences2.PreferenceManager2
import app.lawnchair.smartspace.model.SmartspaceAction
import app.lawnchair.smartspace.model.SmartspaceScores
import app.lawnchair.smartspace.model.SmartspaceTarget
import com.android.launcher3.R
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.withContext

class CalendarEventProvider(context: Context) :
    SmartspaceDataSource(
        context,
        R.string.smartspace_calendar_events,
        { smartspaceCalendarEvents },
    ) {

    private val prefs = PreferenceManager2.getInstance(context)
    private val manualRefresh = MutableStateFlow(0)

    private val refreshTrigger: Flow<Unit> = callbackFlow {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                trySend(Unit)
            }
        }
        val resolver = context.contentResolver
        try {
            resolver.registerContentObserver(CalendarContract.Events.CONTENT_URI, true, observer)
            resolver.registerContentObserver(CalendarContract.Instances.CONTENT_URI, true, observer)
        } catch (e: SecurityException) {
            Log.w(TAG, "Unable to observe calendar changes", e)
        }

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                trySend(Unit)
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_TIME_TICK)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_DATE_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        }
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)

        trySend(Unit)
        awaitClose {
            runCatching { resolver.unregisterContentObserver(observer) }
            runCatching { context.unregisterReceiver(receiver) }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private val rawUpcomingEvents: Flow<Pair<QueryParams, List<SmartspaceTarget>>> = combine(
        refreshTrigger,
        manualRefresh,
        prefs.smartspaceCalendarLookaheadDays.get(),
        prefs.smartspaceCalendarMaxEvents.get(),
        prefs.smartspaceCalendarShowAllDay.get(),
    ) { _, _, lookaheadDays, maxEvents, showAllDay ->
        QueryParams(lookaheadDays, maxEvents, showAllDay)
    }.mapLatest { params ->
        params to loadUpcomingEvents(params, maxLimit = maxOf(params.maxEvents, AGENDA_MAX_LIMIT))
    }

    override val internalTargets: Flow<List<SmartspaceTarget>> = rawUpcomingEvents.map { (params, targets) ->
        targets.take(params.maxEvents)
    }

    val agendaEvents: Flow<List<SmartspaceTarget>> = rawUpcomingEvents.map { (_, targets) ->
        targets
    }

    fun hasCalendarPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALENDAR) ==
            PackageManager.PERMISSION_GRANTED

    override suspend fun requiresSetup(): Boolean = !hasCalendarPermission()

    override suspend fun startSetup(activity: Activity) {
        BlankActivity.requestPermission(activity, Manifest.permission.READ_CALENDAR)
    }

    fun refresh() {
        manualRefresh.value++
        restart()
    }

    private suspend fun loadUpcomingEvents(params: QueryParams, maxLimit: Int): List<SmartspaceTarget> =
        withContext(Dispatchers.IO) {
            if (!hasCalendarPermission()) {
                return@withContext emptyList()
            }

            val now = System.currentTimeMillis()
            val windowEnd = now + TimeUnit.DAYS.toMillis(params.lookaheadDays.toLong())
            val queryStart = now - TimeUnit.DAYS.toMillis(1)
            val queryEnd = windowEnd + TimeUnit.DAYS.toMillis(1)

            val uriBuilder = CalendarContract.Instances.CONTENT_URI.buildUpon()
            ContentUris.appendId(uriBuilder, queryStart)
            ContentUris.appendId(uriBuilder, queryEnd)

            val events = ArrayList<CalendarEvent>()
            val seen = HashSet<Pair<Long, Long>>()

            try {
                context.contentResolver.query(
                    uriBuilder.build(),
                    PROJECTION,
                    null,
                    null,
                    "${CalendarContract.Instances.BEGIN} ASC",
                )?.use { cursor ->
                    val idxEventId = cursor.getColumnIndex(CalendarContract.Instances.EVENT_ID)
                    val idxTitle = cursor.getColumnIndex(CalendarContract.Instances.TITLE)
                    val idxBegin = cursor.getColumnIndex(CalendarContract.Instances.BEGIN)
                    val idxEnd = cursor.getColumnIndex(CalendarContract.Instances.END)
                    val idxAllDay = cursor.getColumnIndex(CalendarContract.Instances.ALL_DAY)
                    val idxLocation = cursor.getColumnIndex(CalendarContract.Instances.EVENT_LOCATION)
                    val idxSelfStatus = cursor.getColumnIndex(CalendarContract.Instances.SELF_ATTENDEE_STATUS)
                    val idxVisible = cursor.getColumnIndex(CalendarContract.Instances.VISIBLE)
                    val idxStatus = cursor.getColumnIndex(CalendarContract.Instances.STATUS)

                    while (cursor.moveToNext()) {
                        if (idxVisible >= 0 && cursor.getInt(idxVisible) == 0) continue
                        if (idxSelfStatus >= 0 &&
                            cursor.getInt(idxSelfStatus) == CalendarContract.Attendees.ATTENDEE_STATUS_DECLINED
                        ) {
                            continue
                        }
                        if (idxStatus >= 0 &&
                            cursor.getInt(idxStatus) == CalendarContract.Events.STATUS_CANCELED
                        ) {
                            continue
                        }

                        val title = if (idxTitle >= 0) cursor.getString(idxTitle)?.trim().orEmpty() else ""
                        if (title.isEmpty()) continue

                        val eventId = if (idxEventId >= 0) cursor.getLong(idxEventId) else continue
                        val rawBegin = if (idxBegin >= 0) cursor.getLong(idxBegin) else continue
                        val rawEnd = if (idxEnd >= 0) cursor.getLong(idxEnd) else rawBegin
                        val allDay = idxAllDay >= 0 && cursor.getInt(idxAllDay) != 0
                        val location = if (idxLocation >= 0) cursor.getString(idxLocation)?.trim().orEmpty() else ""

                        if (allDay && !params.showAllDay) continue

                        val normalizedBegin = if (allDay) utcMidnightToLocalMidnight(rawBegin) else rawBegin
                        val normalizedEnd = if (allDay) utcMidnightToLocalMidnight(rawEnd) else rawEnd

                        if (normalizedEnd <= now || normalizedBegin > windowEnd) continue
                        if (!seen.add(eventId to normalizedBegin)) continue

                        events.add(
                            CalendarEvent(
                                eventId = eventId,
                                title = title,
                                begin = normalizedBegin,
                                end = normalizedEnd,
                                rawBegin = rawBegin,
                                rawEnd = rawEnd,
                                allDay = allDay,
                                location = location,
                            ),
                        )
                    }
                }
            } catch (e: SecurityException) {
                return@withContext emptyList()
            } catch (e: Exception) {
                Log.w(TAG, "Failed to query calendar events", e)
                return@withContext emptyList()
            }

            val icon = Icon.createWithResource(context, R.drawable.ic_calendar_event)
            events
                .sortedWith(
                    compareBy<CalendarEvent> { it.begin }
                        .thenBy { it.allDay }
                        .thenBy { it.title.lowercase(Locale.getDefault()) },
                )
                .take(maxLimit)
                .mapIndexed { index, event ->
                    val intent = Intent(Intent.ACTION_VIEW)
                        .setData(ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, event.eventId))
                        .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, event.rawBegin)
                        .putExtra(CalendarContract.EXTRA_EVENT_END_TIME, event.rawEnd)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

                    val isImminentOrActive =
                        !event.allDay &&
                            (event.begin <= now && event.end > now ||
                                event.begin - now in 1..IMMINENT_THRESHOLD_MS)
                    val score = if (isImminentOrActive) {
                        SmartspaceScores.SCORE_CALENDAR + 0.5f - (index * 0.05f)
                    } else {
                        SmartspaceScores.SCORE_WEATHER - 0.1f - (index * 0.05f)
                    }

                    SmartspaceTarget(
                        id = "calendarEvent_${event.eventId}_${event.begin}",
                        headerAction = SmartspaceAction(
                            id = "calendarEventAction_${event.eventId}_${event.begin}",
                            icon = icon,
                            title = event.title,
                            subtitle = formatEventSubtitle(event, now),
                            intent = intent,
                        ),
                        score = score,
                        featureType = SmartspaceTarget.FeatureType.FEATURE_CALENDAR,
                    )
                }
        }

    private fun utcMidnightToLocalMidnight(utcMillis: Long): Long {
        val utc = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            timeInMillis = utcMillis
        }
        return Calendar.getInstance().apply {
            set(
                utc.get(Calendar.YEAR),
                utc.get(Calendar.MONTH),
                utc.get(Calendar.DAY_OF_MONTH),
                0,
                0,
                0,
            )
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
    }

    private fun formatEventSubtitle(event: CalendarEvent, now: Long): String {
        val timeFormat = DateFormat.getTimeFormat(context)
        val dayFormat = SimpleDateFormat("EEE, MMM d", Locale.getDefault())

        val dayLabel = when {
            isSameDay(event.begin, now) -> context.getString(R.string.smartspace_calendar_today)
            isSameDay(event.begin, now + TimeUnit.DAYS.toMillis(1)) -> context.getString(R.string.smartspace_calendar_tomorrow)
            else -> dayFormat.format(Date(event.begin))
        }

        if (event.allDay) {
            return dayLabel
        }

        val startStr = timeFormat.format(Date(event.begin))
        val endStr = timeFormat.format(Date(event.end))
        val timeRange = if (event.end > event.begin) "$startStr – $endStr" else startStr

        return when {
            event.begin <= now && event.end > now -> {
                context.getString(R.string.smartspace_calendar_now_until, endStr)
            }

            event.begin - now in 1..TimeUnit.MINUTES.toMillis(60) -> {
                val mins = ((event.begin - now + 59_999L) / 60_000L).toInt().coerceAtLeast(1)
                context.getString(R.string.smartspace_calendar_in_minutes, mins, timeRange)
            }

            else -> "$dayLabel, $timeRange"
        }
    }

    private fun isSameDay(a: Long, b: Long): Boolean {
        val calA = Calendar.getInstance().apply { timeInMillis = a }
        val calB = Calendar.getInstance().apply { timeInMillis = b }
        return calA.get(Calendar.YEAR) == calB.get(Calendar.YEAR) &&
            calA.get(Calendar.DAY_OF_YEAR) == calB.get(Calendar.DAY_OF_YEAR)
    }

    private data class QueryParams(
        val lookaheadDays: Int,
        val maxEvents: Int,
        val showAllDay: Boolean,
    )

    private data class CalendarEvent(
        val eventId: Long,
        val title: String,
        val begin: Long,
        val end: Long,
        val rawBegin: Long,
        val rawEnd: Long,
        val allDay: Boolean,
        val location: String,
    )

    companion object {
        private const val TAG = "CalendarEventProvider"
        private const val AGENDA_MAX_LIMIT = 30
        private val IMMINENT_THRESHOLD_MS = TimeUnit.HOURS.toMillis(2)
        private val PROJECTION = arrayOf(
            CalendarContract.Instances.EVENT_ID,
            CalendarContract.Instances.TITLE,
            CalendarContract.Instances.BEGIN,
            CalendarContract.Instances.END,
            CalendarContract.Instances.ALL_DAY,
            CalendarContract.Instances.EVENT_LOCATION,
            CalendarContract.Instances.SELF_ATTENDEE_STATUS,
            CalendarContract.Instances.VISIBLE,
            CalendarContract.Instances.STATUS,
        )
    }
}
