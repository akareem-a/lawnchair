package app.lawnchair.search

import android.app.usage.UsageStats
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.LauncherApps
import android.graphics.Bitmap
import android.util.Log
import com.android.launcher3.AppFilter
import com.android.launcher3.LauncherAppState
import com.android.launcher3.icons.cache.CacheLookupFlag.Companion.DEFAULT_LOOKUP_FLAG
import com.android.launcher3.model.data.AppInfo
import com.android.launcher3.model.data.ItemInfo
import com.android.launcher3.pm.UserCache
import com.android.launcher3.util.ComponentKey
import com.android.launcher3.util.Executors.MODEL_EXECUTOR
import com.android.launcher3.util.MainThreadInitializedObject
import com.android.launcher3.util.SafeCloseable
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext

data class QuickSearchApp(
    val label: String,
    val packageName: String,
    val componentKey: ComponentKey,
    val icon: Bitmap,
    val installOrUpdateTime: Long,
)

data class QuickSearchSnapshot(
    val allApps: List<QuickSearchApp>,
    val frequent: List<QuickSearchApp>,
    val recent: List<QuickSearchApp>,
    val newUpdated: List<QuickSearchApp>,
)

class QuickAppSearchRepository(private val context: Context) : SafeCloseable {

    private val historyPrefs by lazy {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    fun recordLaunch(item: ItemInfo?, intent: Intent?) {
        val pkg = item?.targetComponent?.packageName
            ?: intent?.component?.packageName
            ?: intent?.`package`
            ?: return
        recordPackageLaunch(pkg)
    }

    fun recordPackageLaunch(packageName: String) {
        if (packageName.isEmpty() || packageName == context.packageName) return
        val countKey = "$COUNT_PREFIX$packageName"
        val lastKey = "$LAST_PREFIX$packageName"
        val nextCount = historyPrefs.getInt(countKey, 0) + 1
        historyPrefs.edit()
            .putInt(countKey, nextCount)
            .putLong(lastKey, System.currentTimeMillis())
            .apply()
    }

    suspend fun loadSnapshot(limit: Int = GRID_LIMIT): QuickSearchSnapshot =
        withContext(MODEL_EXECUTOR.asCoroutineDispatcher()) {
            val launcherApps = context.getSystemService(LauncherApps::class.java)
                ?: return@withContext QuickSearchSnapshot(
                    emptyList(),
                    emptyList(),
                    emptyList(),
                    emptyList(),
                )

            val filter = AppFilter(context)
            val iconCache = LauncherAppState.getInstance(context).iconCache
            val pm = context.packageManager
            val seen = HashSet<ComponentKey>()
            val allApps = ArrayList<QuickSearchApp>()

            val profiles = UserCache.INSTANCE.get(context).userProfiles
            for (user in profiles) {
                val activities = try {
                    launcherApps.getActivityList(null, user)
                } catch (e: SecurityException) {
                    Log.w(TAG, "Failed to get activity list for user $user", e)
                    emptyList()
                }
                for (info in activities) {
                    val componentName = info.componentName
                    if (componentName.packageName == context.packageName) continue
                    if (!filter.shouldShowApp(componentName)) continue
                    val key = ComponentKey(componentName, info.user)
                    if (!seen.add(key)) continue

                    val appInfo = AppInfo(context, info, info.user)
                    iconCache.getTitleAndIcon(appInfo, DEFAULT_LOOKUP_FLAG)
                    val label = info.label?.toString().orEmpty().ifEmpty { appInfo.title?.toString().orEmpty() }
                    val installOrUpdateTime = try {
                        val pkgInfo = pm.getPackageInfo(componentName.packageName, 0)
                        maxOf(pkgInfo.firstInstallTime, pkgInfo.lastUpdateTime)
                    } catch (_: Exception) {
                        0L
                    }

                    allApps.add(
                        QuickSearchApp(
                            label = label,
                            packageName = componentName.packageName,
                            componentKey = key,
                            icon = appInfo.bitmap.icon,
                            installOrUpdateTime = installOrUpdateTime,
                        ),
                    )
                }
            }

            val sortedAlpha = allApps.sortedBy { it.label.lowercase(Locale.getDefault()) }

            val now = System.currentTimeMillis()
            val usageStatsManager = context.getSystemService(UsageStatsManager::class.java)
            val usage30d: Map<String, UsageStats> = try {
                usageStatsManager?.queryAndAggregateUsageStats(
                    now - TimeUnit.DAYS.toMillis(30),
                    now,
                ).orEmpty()
            } catch (_: Exception) {
                emptyMap()
            }
            val usage7d: Map<String, UsageStats> = try {
                usageStatsManager?.queryAndAggregateUsageStats(
                    now - TimeUnit.DAYS.toMillis(7),
                    now,
                ).orEmpty()
            } catch (_: Exception) {
                emptyMap()
            }

            val frequent = sortedAlpha
                .sortedWith(
                    compareByDescending<QuickSearchApp> { app ->
                        val stat = usage30d[app.packageName]
                        val fgMinutes = stat?.let {
                            TimeUnit.MILLISECONDS.toMinutes(it.totalTimeInForeground).toDouble()
                        } ?: 0.0
                        val recencyBonus = stat?.takeIf { it.lastTimeUsed > 0L }?.let {
                            val ageHours = (now - it.lastTimeUsed).coerceAtLeast(0L).toDouble() /
                                TimeUnit.HOURS.toMillis(1).toDouble()
                            10.0 / (1.0 + ageHours)
                        } ?: 0.0
                        val localCount = historyPrefs.getInt("$COUNT_PREFIX${app.packageName}", 0)
                        (fgMinutes * 0.5) + recencyBonus + (localCount * 20.0)
                    }.thenBy { it.label.lowercase(Locale.getDefault()) },
                )
                .take(limit)

            val recentCandidates = sortedAlpha.map { app ->
                val usageLast = usage7d[app.packageName]?.lastTimeUsed ?: 0L
                val localLast = historyPrefs.getLong("$LAST_PREFIX${app.packageName}", 0L)
                app to maxOf(usageLast, localLast)
            }
            val hasRecentData = recentCandidates.any { it.second > 0L }
            val recent = if (hasRecentData) {
                recentCandidates
                    .sortedWith(
                        compareByDescending<Pair<QuickSearchApp, Long>> { it.second }
                            .thenBy { it.first.label.lowercase(Locale.getDefault()) },
                    )
                    .map { it.first }
                    .take(limit)
            } else {
                frequent
            }

            val newUpdated = sortedAlpha
                .sortedWith(
                    compareByDescending<QuickSearchApp> { it.installOrUpdateTime }
                        .thenBy { it.label.lowercase(Locale.getDefault()) },
                )
                .take(limit)

            QuickSearchSnapshot(
                allApps = sortedAlpha,
                frequent = frequent,
                recent = recent,
                newUpdated = newUpdated,
            )
        }

    fun filterApps(allApps: List<QuickSearchApp>, query: String): List<QuickSearchApp> {
        val q = query.trim().lowercase(Locale.getDefault())
        if (q.isEmpty()) return emptyList()
        return allApps.mapNotNull { app ->
            val labelLower = app.label.lowercase(Locale.getDefault())
            val pkgLower = app.packageName.lowercase(Locale.getDefault())
            val tier = when {
                labelLower.startsWith(q) -> 0
                labelLower.split(' ', '-', '_', '.').any { it.startsWith(q) } -> 1
                labelLower.contains(q) -> 2
                pkgLower.contains(q) -> 3
                else -> return@mapNotNull null
            }
            app to tier
        }
            .sortedWith(
                compareBy<Pair<QuickSearchApp, Int>> { it.second }
                    .thenBy { it.first.label.lowercase(Locale.getDefault()) },
            )
            .map { it.first }
    }

    override fun close() {
        // No active streams to cancel.
    }

    companion object {
        private const val TAG = "QuickAppSearchRepo"
        private const val PREFS_NAME = "quick_app_search_history"
        private const val COUNT_PREFIX = "count_"
        private const val LAST_PREFIX = "last_"
        const val GRID_LIMIT = 10

        @JvmField
        val INSTANCE = MainThreadInitializedObject(::QuickAppSearchRepository)

        @JvmStatic
        fun getInstance(context: Context): QuickAppSearchRepository = INSTANCE.get(context)!!
    }
}
