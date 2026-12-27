package app.lawnchair.search

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.content.Context
import android.content.Intent
import android.content.pm.LauncherApps
import android.net.Uri
import android.util.Log
import android.view.MotionEvent
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.lifecycleScope
import app.lawnchair.LawnchairLauncher
import app.lawnchair.animateToAllApps
import app.lawnchair.ui.theme.LawnchairTheme
import app.lawnchair.util.ProvideLifecycleState
import com.android.launcher3.AbstractFloatingView
import com.android.launcher3.R
import com.android.launcher3.views.BaseDragLayer
import kotlinx.coroutines.launch

class QuickAppSearchOverlayView(
    private val launcher: LawnchairLauncher,
) : AbstractFloatingView(launcher, null, 0) {

    init {
        layoutParams = BaseDragLayer.LayoutParams(MATCH_PARENT, MATCH_PARENT).apply {
            ignoreInsets = true
        }
        isFocusable = true
        isFocusableInTouchMode = true

        val composeView = ComposeView(launcher).apply {
            layoutParams = LayoutParams(MATCH_PARENT, MATCH_PARENT)
            setContent {
                LawnchairTheme {
                    ProvideLifecycleState {
                        QuickAppSearchScreen(
                            launcher = launcher,
                            onDismiss = { close(true) },
                        )
                    }
                }
            }
        }
        addView(composeView)
    }

    fun show() {
        closeAllOpenViews(launcher)
        val dragLayer = launcher.dragLayer
        (parent as? BaseDragLayer<*>)?.removeView(this)
        alpha = 0f
        dragLayer.addView(this)
        mIsOpen = true
        requestFocus()
        animate()
            .alpha(1f)
            .setDuration(140L)
            .start()
    }

    override fun handleClose(animate: Boolean) {
        if (!mIsOpen) return
        mIsOpen = false
        launcher.hideKeyboard()
        animate().cancel()
        if (animate) {
            animate()
                .alpha(0f)
                .setDuration(120L)
                .setListener(
                    object : AnimatorListenerAdapter() {
                        override fun onAnimationEnd(animation: Animator) {
                            (parent as? BaseDragLayer<*>)?.removeView(this@QuickAppSearchOverlayView)
                        }
                    },
                )
                .start()
        } else {
            (parent as? BaseDragLayer<*>)?.removeView(this)
        }
    }

    override fun isOfType(type: Int): Boolean = (type and TYPE_COMPOSE_VIEW) != 0

    override fun onControllerInterceptTouchEvent(ev: MotionEvent): Boolean = false

    companion object {
        fun show(launcher: LawnchairLauncher) {
            QuickAppSearchOverlayView(launcher).show()
        }
    }
}

private enum class QuickSearchTab(val labelRes: Int) {
    FREQUENT(R.string.quick_search_tab_frequent),
    RECENT(R.string.quick_search_tab_recent),
    NEW_UPDATED(R.string.quick_search_tab_new_updated),
}

@Composable
private fun QuickAppSearchScreen(
    launcher: LawnchairLauncher,
    onDismiss: () -> Unit,
) {
    val repository = remember(launcher) { QuickAppSearchRepository.getInstance(launcher) }
    var snapshot by remember {
        mutableStateOf(
            QuickSearchSnapshot(
                allApps = emptyList(),
                frequent = emptyList(),
                recent = emptyList(),
                newUpdated = emptyList(),
            ),
        )
    }
    val pagerState = rememberPagerState(
        initialPage = 0,
        pageCount = { QuickSearchTab.entries.size },
    )
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf("") }

    val focusRequester = remember { FocusRequester() }
    val keyboardController = LocalSoftwareKeyboardController.current

    LaunchedEffect(Unit) {
        runCatching {
            repository.loadSnapshot()
        }.onSuccess {
            snapshot = it
        }.onFailure {
            Log.e("QuickAppSearch", "Failed to load apps", it)
        }
    }

    LaunchedEffect(Unit) {
        focusRequester.requestFocus()
        keyboardController?.show()
    }

    val filteredApps = remember(snapshot.allApps, query) {
        repository.filterApps(snapshot.allApps, query)
    }

    val isDark = isSystemInDarkTheme()
    val cardColor = if (isDark) {
        Color(0xF21C1C1E)
    } else {
        MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.96f)
    }
    val contentColor = if (isDark) Color.White else MaterialTheme.colorScheme.onSurface
    val mutedColor = contentColor.copy(alpha = 0.65f)
    val dividerColor = contentColor.copy(alpha = 0.12f)
    val indicatorColor = if (isDark) Color.White else MaterialTheme.colorScheme.primary

    Box(
        modifier = Modifier
            .fillMaxSize()
            .clickable(
                indication = null,
                interactionSource = remember { MutableInteractionSource() },
            ) { onDismiss() },
    ) {
        Surface(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .statusBarsPadding()
                .padding(top = 8.dp, start = 10.dp, end = 10.dp)
                .widthIn(max = 560.dp)
                .fillMaxWidth()
                .clickable(
                    indication = null,
                    interactionSource = remember { MutableInteractionSource() },
                ) {},
            shape = RoundedCornerShape(18.dp),
            color = cardColor,
            contentColor = contentColor,
            shadowElevation = 8.dp,
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                // Header search bar row
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(54.dp)
                        .padding(horizontal = 6.dp),
                ) {
                    IconButton(
                        onClick = {
                            onDismiss()
                            launcher.lifecycleScope.launch {
                                launcher.animateToAllApps()
                            }
                        },
                    ) {
                        Icon(
                            painter = painterResource(id = R.drawable.ic_apps),
                            contentDescription = stringResource(id = R.string.all_apps_button_label),
                            tint = contentColor,
                            modifier = Modifier.size(22.dp),
                        )
                    }

                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .padding(horizontal = 4.dp),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        if (query.isEmpty()) {
                            Text(
                                text = stringResource(id = R.string.quick_search_hint),
                                color = mutedColor,
                                fontSize = 18.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        BasicTextField(
                            value = query,
                            onValueChange = { query = it },
                            singleLine = true,
                            textStyle = TextStyle(
                                color = contentColor,
                                fontSize = 18.sp,
                            ),
                            cursorBrush = SolidColor(indicatorColor),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                            keyboardActions = KeyboardActions(
                                onSearch = {
                                    val firstMatch = filteredApps.firstOrNull()
                                    if (firstMatch != null) {
                                        launchQuickApp(launcher, firstMatch)
                                        onDismiss()
                                    } else if (query.isNotBlank()) {
                                        openPlayStore(launcher, query)
                                        onDismiss()
                                    }
                                },
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .focusRequester(focusRequester),
                        )
                    }

                    if (query.isNotEmpty()) {
                        IconButton(onClick = { query = "" }) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = null,
                                tint = mutedColor,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }

                    IconButton(
                        onClick = {
                            openPlayStore(launcher, query)
                            onDismiss()
                        },
                    ) {
                        PlayStoreTriangleIcon(
                            color = contentColor,
                            modifier = Modifier.size(22.dp),
                        )
                    }
                }

                if (query.isBlank()) {
                    // 3 Tabs: FREQUENT | RECENT | NEW/UPDATED
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        QuickSearchTab.entries.forEachIndexed { index, tab ->
                            val selected = pagerState.currentPage == index
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier
                                    .weight(1f)
                                    .clickable {
                                        scope.launch {
                                            pagerState.animateScrollToPage(index)
                                        }
                                    }
                                    .padding(top = 8.dp, bottom = 8.dp, start = 4.dp, end = 4.dp),
                            ) {
                                Text(
                                    text = stringResource(id = tab.labelRes),
                                    fontSize = 12.sp,
                                    letterSpacing = 0.5.sp,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                    color = if (selected) contentColor else mutedColor,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }

                    BoxWithConstraints(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(2.dp),
                    ) {
                        val tabWidth = maxWidth / QuickSearchTab.entries.size
                        val indicatorOffset =
                            tabWidth * (pagerState.currentPage + pagerState.currentPageOffsetFraction)
                        Box(
                            modifier = Modifier
                                .offset(x = indicatorOffset)
                                .width(tabWidth)
                                .height(2.dp)
                                .background(indicatorColor),
                        )
                    }

                    HorizontalDivider(thickness = 1.dp, color = dividerColor)

                    HorizontalPager(
                        state = pagerState,
                        verticalAlignment = Alignment.Top,
                        modifier = Modifier.fillMaxWidth(),
                    ) { page ->
                        val tabApps = when (QuickSearchTab.entries[page]) {
                            QuickSearchTab.FREQUENT -> snapshot.frequent
                            QuickSearchTab.RECENT -> snapshot.recent
                            QuickSearchTab.NEW_UPDATED -> snapshot.newUpdated
                        }

                        QuickAppGrid(
                            apps = tabApps,
                            contentColor = contentColor,
                            onAppClick = { app ->
                                launchQuickApp(launcher, app)
                                onDismiss()
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 6.dp, vertical = 12.dp),
                        )
                    }
                } else {
                    HorizontalDivider(thickness = 1.dp, color = dividerColor)

                    if (filteredApps.isEmpty()) {
                        Text(
                            text = stringResource(id = R.string.quick_search_no_results),
                            color = mutedColor,
                            fontSize = 14.sp,
                            textAlign = TextAlign.Center,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 24.dp),
                        )
                    } else {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 220.dp)
                                .verticalScroll(rememberScrollState()),
                        ) {
                            QuickAppGrid(
                                apps = filteredApps,
                                contentColor = contentColor,
                                onAppClick = { app ->
                                    launchQuickApp(launcher, app)
                                    onDismiss()
                                },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 6.dp, vertical = 12.dp),
                            )
                        }
                    }

                    HorizontalDivider(thickness = 1.dp, color = dividerColor)

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                openPlayStore(launcher, query)
                                onDismiss()
                            }
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                    ) {
                        PlayStoreTriangleIcon(
                            color = indicatorColor,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Text(
                            text = stringResource(id = R.string.quick_search_play_store_query, query.trim()),
                            color = contentColor,
                            fontSize = 14.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun QuickAppGrid(
    apps: List<QuickSearchApp>,
    contentColor: Color,
    onAppClick: (QuickSearchApp) -> Unit,
    modifier: Modifier = Modifier,
) {
    val rows = remember(apps) { apps.chunked(5) }
    Column(
        verticalArrangement = Arrangement.spacedBy(12.dp),
        modifier = modifier,
    ) {
        rows.forEach { rowApps ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                rowApps.forEach { app ->
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(12.dp))
                            .clickable { onAppClick(app) }
                            .padding(vertical = 4.dp, horizontal = 2.dp),
                    ) {
                        Image(
                            bitmap = app.icon.asImageBitmap(),
                            contentDescription = app.label,
                            modifier = Modifier.size(48.dp),
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = app.label,
                            color = contentColor,
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
                repeat(5 - rowApps.size) {
                    Spacer(modifier = Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun PlayStoreTriangleIcon(
    color: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val strokeWidth = w * 0.09f

        val topLeft = Offset(w * 0.16f, h * 0.12f)
        val bottomLeft = Offset(w * 0.16f, h * 0.88f)
        val rightTip = Offset(w * 0.88f, h * 0.50f)

        val triangle = Path().apply {
            moveTo(topLeft.x, topLeft.y)
            lineTo(rightTip.x, rightTip.y)
            lineTo(bottomLeft.x, bottomLeft.y)
            close()
        }
        drawPath(
            path = triangle,
            color = color,
            style = Stroke(
                width = strokeWidth,
                cap = StrokeCap.Round,
                join = StrokeJoin.Round,
            ),
        )
        drawLine(
            color = color,
            start = topLeft,
            end = Offset(w * 0.66f, h * 0.62f),
            strokeWidth = strokeWidth * 0.8f,
            cap = StrokeCap.Round,
        )
        drawLine(
            color = color,
            start = bottomLeft,
            end = Offset(w * 0.66f, h * 0.38f),
            strokeWidth = strokeWidth * 0.8f,
            cap = StrokeCap.Round,
        )
    }
}

private fun launchQuickApp(launcher: LawnchairLauncher, app: QuickSearchApp) {
    try {
        val launcherApps = launcher.getSystemService(LauncherApps::class.java)
        if (launcherApps != null) {
            launcherApps.startMainActivity(
                app.componentKey.componentName,
                app.componentKey.user,
                null,
                null,
            )
            QuickAppSearchRepository.getInstance(launcher).recordPackageLaunch(app.packageName)
            return
        }
    } catch (_: Exception) {
        // Fall through to PackageManager intent launch.
    }
    try {
        val intent = launcher.packageManager.getLaunchIntentForPackage(app.packageName)
        if (intent != null) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            launcher.startActivity(intent)
            QuickAppSearchRepository.getInstance(launcher).recordPackageLaunch(app.packageName)
        }
    } catch (_: Exception) {
        // Ignore launch failure.
    }
}

private fun openPlayStore(context: Context, query: String) {
    val trimmed = query.trim()
    if (trimmed.isEmpty()) {
        val launchIntent = context.packageManager.getLaunchIntentForPackage("com.android.vending")
        if (launchIntent != null) {
            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(launchIntent)
            return
        }
        val webIntent = Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(webIntent) }
        return
    }
    val encoded = Uri.encode(trimmed)
    val marketIntent = Intent(Intent.ACTION_VIEW, Uri.parse("market://search?q=$encoded&c=apps"))
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    if (runCatching { context.startActivity(marketIntent) }.isFailure) {
        val webIntent = Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/search?q=$encoded&c=apps"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(webIntent) }
    }
}
