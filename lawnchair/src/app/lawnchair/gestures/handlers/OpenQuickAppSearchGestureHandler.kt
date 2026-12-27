package app.lawnchair.gestures.handlers

import android.content.Context
import app.lawnchair.LawnchairLauncher
import app.lawnchair.search.QuickAppSearchOverlayView

class OpenQuickAppSearchGestureHandler(context: Context) : GestureHandler(context) {
    override suspend fun onTrigger(launcher: LawnchairLauncher) {
        QuickAppSearchOverlayView.show(launcher)
    }
}
