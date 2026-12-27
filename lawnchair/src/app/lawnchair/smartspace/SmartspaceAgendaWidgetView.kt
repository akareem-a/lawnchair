package app.lawnchair.smartspace

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.provider.CalendarContract
import android.text.TextUtils
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.view.isVisible
import app.lawnchair.BlankActivity
import app.lawnchair.smartspace.model.SmartspaceTarget
import app.lawnchair.smartspace.provider.SmartspaceProvider
import app.lawnchair.ui.preferences.PreferenceActivity
import app.lawnchair.ui.preferences.navigation.Smartspace
import app.lawnchair.util.repeatOnAttached
import com.android.launcher3.R
import com.android.launcher3.util.Themes
import com.android.launcher3.widget.LauncherAppWidgetHostView
import kotlin.math.abs
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch

/**
 * Resizable Chronus-style home screen widget that combines live Date + Weather
 * at the top with a vertical list of upcoming calendar events below.
 * Resizing the widget taller or shorter dynamically adjusts how many events appear.
 */
class SmartspaceAgendaWidgetView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : LinearLayout(context, attrs) {

    private val provider = SmartspaceProvider.INSTANCE.get(context)
    private val primaryTextColor = runCatching {
        Themes.getAttrColor(context, R.attr.workspaceTextColor)
    }.getOrDefault(Color.WHITE)
    private val secondaryTextColor = ColorUtils.setAlphaComponent(primaryTextColor, 210)

    private val headerRow: LinearLayout
    private val dateView: IcuDateTextView
    private val weatherView: DoubleShadowTextView
    private val agendaBody: LinearLayout
    private val eventsScrollView: AgendaScrollView
    private val eventsColumn: LinearLayout

    private var latestEvents: List<SmartspaceTarget> = emptyList()
    private var showAgenda: Boolean = true
    private var lastRenderKey: Any? = null
    private var taggedScrollable: Boolean = false
    private var lastCalculatedHeight: Int = -1

    init {
        orientation = VERTICAL
        val hPad = dpToPx(12f)
        val vPad = dpToPx(8f)
        setPadding(hPad, vPad, hPad, vPad)

        // Header Row: Date on left, Weather chip on right
        headerRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        }

        dateView = IcuDateTextView(context).apply {
            setTextColor(primaryTextColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            isLongClickable = false
            layoutParams = LayoutParams(0, WRAP_CONTENT, 1f)
            setOnClickListener {
                runCatching {
                    context.startActivity(BcSmartSpaceUtil.getOpenCalendarIntent())
                }
            }
        }
        headerRow.addView(dateView)

        weatherView = DoubleShadowTextView(context).apply {
            setTextColor(primaryTextColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            isSingleLine = true
            gravity = Gravity.CENTER_VERTICAL
            compoundDrawablePadding = dpToPx(6f)
            isLongClickable = false
            isVisible = false
            val padStart = dpToPx(12f)
            setPadding(padStart, 0, 0, 0)
            layoutParams = LayoutParams(WRAP_CONTENT, WRAP_CONTENT)
        }
        headerRow.addView(weatherView)

        addView(headerRow)

        // Agenda Body: Left icon rail + right vertically scrollable events list
        agendaBody = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.TOP
            setPadding(0, dpToPx(8f), 0, 0)
            layoutParams = LayoutParams(MATCH_PARENT, 0, 1f)
        }

        val leftRail = LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = LayoutParams(dpToPx(28f), WRAP_CONTENT)
        }

        val calIcon = ImageView(context).apply {
            val size = dpToPx(20f)
            val raw = ContextCompat.getDrawable(context, R.drawable.ic_calendar_event)?.mutate()
            val iconDrawable = raw?.let {
                it.setTint(primaryTextColor)
                it.setBounds(0, 0, size, size)
                DoubleShadowIconDrawable(it, context)
            }
            setImageDrawable(iconDrawable)
            contentDescription = context.getString(R.string.smartspace_calendar_events)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            isLongClickable = false
            layoutParams = LayoutParams(dpToPx(28f), dpToPx(28f))
            setOnClickListener {
                runCatching {
                    context.startActivity(BcSmartSpaceUtil.getOpenCalendarIntent())
                }
            }
        }
        leftRail.addView(calIcon)

        val addIcon = ImageView(context).apply {
            val size = dpToPx(20f)
            val raw = ContextCompat.getDrawable(context, R.drawable.ic_add_event)?.mutate()
            val iconDrawable = raw?.let {
                it.setTint(primaryTextColor)
                it.setBounds(0, 0, size, size)
                DoubleShadowIconDrawable(it, context)
            }
            setImageDrawable(iconDrawable)
            contentDescription = context.getString(R.string.smartspace_calendar_add_event)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            isLongClickable = false
            layoutParams = LayoutParams(dpToPx(28f), dpToPx(28f)).apply {
                topMargin = dpToPx(10f)
            }
            setOnClickListener {
                val addIntent = Intent(Intent.ACTION_INSERT)
                    .setData(CalendarContract.Events.CONTENT_URI)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                runCatching { context.startActivity(addIntent) }
            }
        }
        leftRail.addView(addIcon)

        agendaBody.addView(leftRail)

        eventsScrollView = AgendaScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            isVerticalFadingEdgeEnabled = true
            setFadingEdgeLength(dpToPx(20f))
            overScrollMode = OVER_SCROLL_IF_CONTENT_SCROLLS
            isFillViewport = false
            isNestedScrollingEnabled = false
            layoutParams = LayoutParams(0, MATCH_PARENT, 1f).apply {
                marginStart = dpToPx(10f)
            }
        }

        eventsColumn = LinearLayout(context).apply {
            orientation = VERTICAL
            layoutParams = FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        }
        eventsScrollView.addView(eventsColumn)
        agendaBody.addView(eventsScrollView)

        addView(agendaBody)

        repeatOnAttached {
            provider.weatherTarget
                .onEach(::bindWeather)
                .launchIn(this)

            provider.agendaEvents
                .onEach { events ->
                    latestEvents = events
                    renderAgenda()
                }
                .launchIn(this)
        }

        renderAgenda()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        recalculateAgendaVisibility(h)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        val h = b - t
        if (h > 0 && h != lastCalculatedHeight) {
            post { recalculateAgendaVisibility(h) }
        }
    }

    private fun recalculateAgendaVisibility(totalHeight: Int) {
        if (totalHeight <= 0) return
        lastCalculatedHeight = totalHeight
        val headerH = headerRow.measuredHeight.takeIf { it > 0 } ?: dpToPx(36f)
        val availableH = (totalHeight - paddingTop - paddingBottom - headerH - dpToPx(8f)).coerceAtLeast(0)
        val shouldShow = availableH >= dpToPx(36f)
        if (shouldShow != showAgenda) {
            showAgenda = shouldShow
            renderAgenda(force = true)
        }
        post { updateScrollableTag() }
    }

    fun canScrollAgendaVertically(): Boolean = agendaBody.isVisible &&
        (eventsScrollView.canScrollVertically(1) || eventsScrollView.canScrollVertically(-1))

    private fun updateScrollableTag() {
        val canScroll = canScrollAgendaVertically()
        if (canScroll != taggedScrollable) {
            taggedScrollable = canScroll
            post { (parent as? LauncherAppWidgetHostView)?.requestLayout() }
        }
    }

    private fun cancelHostLongPress() {
        var p = parent
        while (p != null) {
            if (p is LauncherAppWidgetHostView || p is SmartspaceViewContainer) {
                (p as View).cancelLongPress()
                return
            }
            p = p.parent
        }
    }

    private fun bindWeather(target: SmartspaceTarget?) {
        val action = target?.headerAction
        val tempText = action?.subtitle
        if (action == null || tempText.isNullOrEmpty()) {
            weatherView.isVisible = false
            return
        }
        val iconSize = dpToPx(22f)
        val rawIcon = BcSmartSpaceUtil.getIconDrawable(action.icon, context)?.apply {
            setTintList(null)
            setBounds(0, 0, iconSize, iconSize)
        }
        val shadowIcon = rawIcon?.let {
            DoubleShadowIconDrawable(it, context)
        }
        weatherView.text = tempText
        weatherView.setCompoundDrawablesRelative(shadowIcon, null, null, null)
        weatherView.isVisible = true
        BcSmartSpaceUtil.setOnClickListener(weatherView, action, null, TAG)
    }

    private fun renderAgenda(force: Boolean = false) {
        if (!showAgenda) {
            agendaBody.isVisible = false
            lastRenderKey = null
            updateScrollableTag()
            return
        }
        agendaBody.isVisible = true

        val hasPerm = provider.calendarEventProvider.hasCalendarPermission()
        val renderKey = Pair(
            hasPerm,
            if (hasPerm) {
                latestEvents.map {
                    Triple(
                        it.id,
                        it.headerAction?.title?.toString(),
                        it.headerAction?.subtitle?.toString(),
                    )
                }
            } else {
                emptyList()
            },
        )
        if (!force && renderKey == lastRenderKey) {
            return
        }

        val previousScrollY = eventsScrollView.scrollY
        lastRenderKey = renderKey
        eventsColumn.removeAllViews()

        if (!hasPerm) {
            val row = createTextRow(
                title = context.getString(R.string.smartspace_calendar_grant_permission),
                subtitle = null,
            )
            row.setOnClickListener {
                val activity = context.findActivity()
                if (activity != null) {
                    MainScope().launch {
                        val granted = BlankActivity.requestPermission(
                            activity,
                            android.Manifest.permission.READ_CALENDAR,
                        )
                        if (granted) {
                            provider.calendarEventProvider.refresh()
                        }
                    }
                } else {
                    runCatching {
                        context.startActivity(PreferenceActivity.createIntent(context, Smartspace))
                    }
                }
            }
            eventsColumn.addView(row)
            eventsScrollView.post {
                eventsScrollView.scrollTo(0, previousScrollY)
                updateScrollableTag()
            }
            return
        }

        if (latestEvents.isEmpty()) {
            val emptyRow = createTextRow(
                title = context.getString(R.string.smartspace_calendar_no_events),
                subtitle = null,
                muted = true,
            )
            emptyRow.setOnClickListener {
                runCatching {
                    context.startActivity(BcSmartSpaceUtil.getOpenCalendarIntent())
                }
            }
            eventsColumn.addView(emptyRow)
            eventsScrollView.post {
                eventsScrollView.scrollTo(0, previousScrollY)
                updateScrollableTag()
            }
            return
        }

        latestEvents.forEachIndexed { index, target ->
            val action = target.headerAction ?: return@forEachIndexed
            val row = createTextRow(
                title = action.title?.toString().orEmpty(),
                subtitle = action.subtitle?.toString(),
            ).apply {
                if (index > 0) {
                    (layoutParams as MarginLayoutParams).topMargin = dpToPx(2f)
                }
            }
            BcSmartSpaceUtil.setOnClickListener(row, action, null, TAG)
            eventsColumn.addView(row)
        }
        eventsScrollView.post {
            eventsScrollView.scrollTo(0, previousScrollY)
            updateScrollableTag()
        }
    }

    private fun createTextRow(
        title: String,
        subtitle: String?,
        muted: Boolean = false,
    ): LinearLayout {
        val row = LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            isLongClickable = false
            val outValue = TypedValue()
            if (context.theme.resolveAttribute(android.R.attr.selectableItemBackground, outValue, true)) {
                setBackgroundResource(outValue.resourceId)
            }
            setPadding(dpToPx(4f), dpToPx(3f), dpToPx(4f), dpToPx(3f))
            minimumHeight = dpToPx(42f)
            layoutParams = LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        }

        val titleView = DoubleShadowTextView(context).apply {
            text = title
            setTextColor(if (muted) secondaryTextColor else primaryTextColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        }
        row.addView(titleView)

        if (!subtitle.isNullOrEmpty()) {
            val subtitleView = DoubleShadowTextView(context).apply {
                text = subtitle
                setTextColor(secondaryTextColor)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LayoutParams(MATCH_PARENT, WRAP_CONTENT)
            }
            row.addView(subtitleView)
        }

        return row
    }

    private fun Context.findActivity(): Activity? {
        var current: Context? = this
        while (current is ContextWrapper) {
            if (current is Activity) return current
            current = current.baseContext
        }
        return null
    }

    private fun dpToPx(dp: Float): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, dp, resources.displayMetrics).toInt()

    private inner class AgendaScrollView(context: Context) : ScrollView(context) {
        private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
        private var downX = 0f
        private var downY = 0f
        private var hasCancelledHostLongPress = false

        override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.x
                    downY = ev.y
                    hasCancelledHostLongPress = false
                }

                MotionEvent.ACTION_MOVE -> {
                    if (!hasCancelledHostLongPress &&
                        (abs(ev.x - downX) > touchSlop || abs(ev.y - downY) > touchSlop)
                    ) {
                        hasCancelledHostLongPress = true
                        cancelHostLongPress()
                    }
                }
            }
            return super.dispatchTouchEvent(ev)
        }

        override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
            if (ev.actionMasked == MotionEvent.ACTION_MOVE) {
                val dx = abs(ev.x - downX)
                val dy = abs(ev.y - downY)
                if (dx > dy && dx > touchSlop) {
                    return false
                }
            }
            return super.onInterceptTouchEvent(ev)
        }

        override fun onScrollChanged(l: Int, t: Int, oldl: Int, oldt: Int) {
            super.onScrollChanged(l, t, oldl, oldt)
            if (!hasCancelledHostLongPress) {
                hasCancelledHostLongPress = true
                cancelHostLongPress()
            }
        }
    }

    companion object {
        private const val TAG = "SmartspaceAgendaWidget"
    }
}
