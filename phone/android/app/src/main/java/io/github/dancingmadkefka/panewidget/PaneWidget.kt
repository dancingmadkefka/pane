package io.github.dancingmadkefka.panewidget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.SizeF
import android.widget.RemoteViews
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

class PaneWidget : AppWidgetProvider() {

    override fun onEnabled(context: Context) = schedule(context)

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        schedule(context)
        redrawAll(context)
        refreshNow(context)
    }

    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, id: Int, options: Bundle) {
        redraw(context, manager, id)
    }

    override fun onDisabled(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork(PERIODIC)
    }

    /** Handles the two tap targets. */
    class Actions : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ACTION_FLIP -> {
                    UsageRepo.toggleShowUsed(context)
                    redrawAll(context)
                }
                ACTION_REFRESH -> refreshNow(context)
            }
        }
    }

    class RefreshWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
        override suspend fun doWork(): Result {
            withContext(Dispatchers.IO) { UsageRepo.refresh(applicationContext) }
            redrawAll(applicationContext)
            return Result.success()
        }
    }

    companion object {
        private const val PERIODIC = "pane-periodic"
        private const val ONESHOT = "pane-now"
        private const val ACTION_FLIP = "io.github.dancingmadkefka.panewidget.FLIP"
        private const val ACTION_REFRESH = "io.github.dancingmadkefka.panewidget.REFRESH"

        private fun schedule(ctx: Context) {
            val req = PeriodicWorkRequestBuilder<RefreshWorker>(15, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(ctx).enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.KEEP, req)
        }

        fun refreshNow(ctx: Context) {
            val req = OneTimeWorkRequestBuilder<RefreshWorker>()
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .build()
            WorkManager.getInstance(ctx).enqueueUniqueWork(ONESHOT, ExistingWorkPolicy.REPLACE, req)
        }

        fun redrawAll(ctx: Context) {
            val mgr = AppWidgetManager.getInstance(ctx)
            for (id in mgr.getAppWidgetIds(ComponentName(ctx, PaneWidget::class.java))) redraw(ctx, mgr, id)
        }

        private fun broadcast(ctx: Context, action: String, code: Int): PendingIntent =
            PendingIntent.getBroadcast(
                ctx, code,
                Intent(ctx, Actions::class.java).setAction(action),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )

        private fun openApp(ctx: Context): PendingIntent =
            PendingIntent.getActivity(
                ctx, 0,
                Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )

        /** Portrait size in dp: the launcher reports one size per orientation. */
        private fun sizeDp(mgr: AppWidgetManager, id: Int): SizeF {
            val o = mgr.getAppWidgetOptions(id)
            @Suppress("DEPRECATION")
            val sizes = o.getParcelableArrayList<SizeF>(AppWidgetManager.OPTION_APPWIDGET_SIZES)
            if (!sizes.isNullOrEmpty()) return sizes.maxByOrNull { it.height }!!
            val w = o.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 250)
            val h = o.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 250)
            return SizeF(w.toFloat(), h.toFloat())
        }

        /** The launcher's widget corner radius (Android 12+ system dimension). */
        fun cornerDp(ctx: Context): Float {
            val res = ctx.resources
            return res.getDimension(android.R.dimen.system_app_widget_background_radius) / res.displayMetrics.density
        }

        /** Largest placed portrait widget size, for live preview inside the app. */
        fun currentWidgetSizeDp(ctx: Context): SizeF? {
            val mgr = AppWidgetManager.getInstance(ctx)
            val ids = mgr.getAppWidgetIds(ComponentName(ctx, PaneWidget::class.java))
            if (ids.isEmpty()) return null
            return ids.map { sizeDp(mgr, it) }.maxByOrNull { it.width * it.height }
        }

        private fun redraw(ctx: Context, mgr: AppWidgetManager, id: Int) {
            val size = sizeDp(mgr, id)
            val state = UsageRepo.load(ctx)
            val bmp = Renderer.render(
                size.width.coerceAtLeast(120f), size.height.coerceAtLeast(80f), ctx.resources.displayMetrics.density,
                state, UsageRepo.showUsed(ctx), ctx.isNightMode(), System.currentTimeMillis(),
                cornerDp(ctx),
            )
            val views = RemoteViews(ctx.packageName, R.layout.widget).apply {
                setImageViewBitmap(R.id.panel, bmp)
                val open = openApp(ctx)
                if (state.configured) {
                    setOnClickPendingIntent(R.id.tap_open, open)
                    setOnClickPendingIntent(R.id.tap_refresh, broadcast(ctx, ACTION_REFRESH, 1))
                    setOnClickPendingIntent(R.id.tap_flip, broadcast(ctx, ACTION_FLIP, 2))
                } else {
                    val label = ctx.getString(R.string.open_to_connect)
                    for (target in intArrayOf(R.id.tap_open, R.id.tap_refresh, R.id.tap_flip)) {
                        setOnClickPendingIntent(target, open)
                        setContentDescription(target, label)
                    }
                }
            }
            mgr.updateAppWidget(id, views)
        }
    }
}
