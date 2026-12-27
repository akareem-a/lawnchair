package app.lawnchair.smartspace

import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import com.android.launcher3.BuildConfig

class SmartspaceAgendaAppWidgetProvider : AppWidgetProvider() {

    companion object {
        @JvmField
        val componentName = ComponentName(
            BuildConfig.APPLICATION_ID,
            SmartspaceAgendaAppWidgetProvider::class.java.name,
        )
    }
}
