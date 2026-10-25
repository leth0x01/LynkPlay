package com.diplay.home

import android.app.Activity
import android.app.AlertDialog
import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.util.SizeF
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

/**
 * A column of standard Android widgets: any installed provider, added from a list, bound with the
 * owner's consent, configured when the provider asks, kept in order across restarts, and removed
 * in edit mode.
 */
class WidgetBoard(private val activity: Activity, private val column: LinearLayout) {
    private val manager = AppWidgetManager.getInstance(activity)
    private val host = AppWidgetHost(activity, HOST_ID)
    private val prefs = activity.getSharedPreferences("widgets", Activity.MODE_PRIVATE)
    private data class Pending(val id: Int, val phase: Int, val provider: String, val request: Int = 0)
    private val displayedIds = mutableSetOf<Int>()
    private val removeButtons = mutableListOf<View>()

    var editing = false
        set(value) {
            field = value
            removeButtons.forEach { it.visibility = if (value) View.VISIBLE else View.GONE }
        }

    fun restore() {
        val ids = savedIds().distinct()
        val kept = ids.filter { id ->
            val info = manager.getAppWidgetInfo(id)
            if (info == null) host.deleteAppWidgetId(id) else addView(id, info)
            info != null
        }
        if (kept != ids) save(kept)
    }

    fun startListening() = runCatching { host.startListening() }

    fun stopListening() = runCatching { host.stopListening() }

    /** Shows every installed widget, by app and name. */
    fun pick() {
        // An external activity may never return. Removal is an explicit abandonment, never a timeout.
        pending()?.let { transaction ->
            AlertDialog.Builder(activity)
                .setTitle(R.string.home_add_widget)
                .setItems(arrayOf(activity.getString(R.string.home_remove_widget))) { _, _ ->
                    if (pending() == transaction) cancel(transaction.id)
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
            return
        }
        val providers = manager.installedProviders.sortedWith(
            compareBy({ appLabel(it) }, { it.loadLabel(activity.packageManager) }),
        )
        if (providers.isEmpty()) {
            Toast.makeText(activity, R.string.home_no_widgets, Toast.LENGTH_LONG).show()
            return
        }
        val labels = providers.map { "${appLabel(it)} · ${it.loadLabel(activity.packageManager)}" }.toTypedArray()
        AlertDialog.Builder(activity)
            .setTitle(R.string.home_add_widget)
            .setItems(labels) { _, index -> add(providers[index]) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun add(info: AppWidgetProviderInfo) {
        if (pending() != null) return
        val id = host.allocateAppWidgetId()
        if (!persist(Pending(id, REQUEST_BIND, info.provider.flattenToString()))) {
            cancel(id)
            return
        }
        if (manager.bindAppWidgetIdIfAllowed(id, info.provider)) {
            configure(id, info)
            return
        }
        val consent = Intent(AppWidgetManager.ACTION_APPWIDGET_BIND)
            .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
            .putExtra(AppWidgetManager.EXTRA_APPWIDGET_PROVIDER, info.provider)
        try {
            @Suppress("DEPRECATION")
            activity.startActivityForResult(consent, pending()!!.request)
        } catch (_: ActivityNotFoundException) {
            // BYD has no consent screen; the owner allows binding once over adb.
            cancel(id)
            AlertDialog.Builder(activity)
                .setTitle(R.string.home_allow_widgets)
                .setMessage(
                    activity.getString(R.string.home_allow_widgets_description, activity.packageName),
                )
                .setPositiveButton(android.R.string.ok, null)
                .show()
        }
    }

    private fun configure(id: Int, info: AppWidgetProviderInfo) {
        if (info.configure == null) {
            commit(id)
            return
        }
        if (!persist(Pending(id, REQUEST_CONFIGURE, info.provider.flattenToString()))) {
            cancel(id)
            return
        }
        try {
            host.startAppWidgetConfigureActivityForResult(activity, id, 0, pending()!!.request, null)
        } catch (_: ActivityNotFoundException) {
            commit(id)
        }
    }

    /** Pass the activity's results here. Returns whether it was one of ours. */
    fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent? = null): Boolean {
        if (requestCode !in FIRST_REQUEST..LAST_REQUEST) return false
        val transaction = pending() ?: return true
        if (requestCode != transaction.request) return true
        val id = transaction.id
        if (data?.hasExtra(AppWidgetManager.EXTRA_APPWIDGET_ID) == true &&
            data.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, -1) != id) return true
        // Never use an untrusted returned ID to commit or delete another widget.
        if (id !in host.appWidgetIds) {
            clearPending().commit()
            return true
        }
        if (resultCode != Activity.RESULT_OK) {
            cancel(id)
            return true
        }
        val info = manager.getAppWidgetInfo(id)
        when {
            info == null || info.provider.flattenToString() != transaction.provider -> cancel(id)
            transaction.phase == REQUEST_BIND -> configure(id, info)
            else -> commit(id)
        }
        return true
    }

    private fun pending(): Pending? {
        val id = prefs.getInt(KEY_PENDING_ID, -1)
        val phase = prefs.getInt(KEY_PENDING_PHASE, -1)
        val provider = prefs.getString(KEY_PENDING_PROVIDER, null) ?: return null
        val request = prefs.getInt(KEY_PENDING_REQUEST, 0)
        return if (id >= 0 && request in FIRST_REQUEST..LAST_REQUEST &&
            (phase == REQUEST_BIND || phase == REQUEST_CONFIGURE)) Pending(id, phase, provider, request) else null
    }

    private fun persist(transaction: Pending): Boolean {
        // Different request codes isolate even null-Intent late results from a later transaction.
        val previous = prefs.getInt(KEY_LAST_REQUEST, FIRST_REQUEST - 1)
        val request = if (previous < LAST_REQUEST) previous + 1 else FIRST_REQUEST
        return prefs.edit().putInt(KEY_PENDING_ID, transaction.id).putInt(KEY_PENDING_PHASE, transaction.phase)
            .putString(KEY_PENDING_PROVIDER, transaction.provider).putInt(KEY_PENDING_REQUEST, request)
            .putInt(KEY_LAST_REQUEST, request).commit()
    }

    private fun clearPending() = prefs.edit().remove(KEY_PENDING_ID).remove(KEY_PENDING_PHASE)
        .remove(KEY_PENDING_PROVIDER).remove(KEY_PENDING_REQUEST)

    private fun cancel(id: Int) {
        // Delete only this host's transaction. Repeated/late results then have nothing to consume.
        if (id in host.appWidgetIds) host.deleteAppWidgetId(id)
        clearPending().commit()
    }

    private fun commit(id: Int) {
        val info = manager.getAppWidgetInfo(id) ?: run { cancel(id); return }
        // The durable list and transaction completion are one write, before creating the view.
        if (clearPending().putString(KEY_IDS, (savedIds() + id).distinct().joinToString(",")).commit()) {
            addView(id, info)
        }
    }

    private fun addView(id: Int, info: AppWidgetProviderInfo) {
        if (!displayedIds.add(id)) return
        val density = activity.resources.displayMetrics.density
        val height = maxOf(info.minHeight, (MIN_HEIGHT_DP * density).toInt())
        val widget = host.createView(activity.applicationContext, id, info)
        val remove = TextView(activity).apply {
            text = "✕"
            contentDescription = activity.getString(R.string.home_remove_widget)
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0xE6C62828.toInt()) }
            visibility = if (editing) View.VISIBLE else View.GONE
        }
        val card = FrameLayout(activity).apply {
            background = GradientDrawable().apply { cornerRadius = 20 * density; setColor(PANEL) }
            setPadding((8 * density).toInt(), (8 * density).toInt(), (8 * density).toInt(), (8 * density).toInt())
            addView(widget, FrameLayout.LayoutParams(-1, -1))
            addView(remove, FrameLayout.LayoutParams((44 * density).toInt(), (44 * density).toInt(), Gravity.TOP or Gravity.END))
        }
        remove.setOnClickListener {
            column.removeView(card)
            removeButtons.remove(remove)
            displayedIds.remove(id)
            host.deleteAppWidgetId(id)
            save(savedIds() - id)
        }
        removeButtons += remove
        column.addView(card, LinearLayout.LayoutParams(-1, height).apply { bottomMargin = (16 * density).toInt() })
        // Keep the provider's size contract in sync without replacing the host view or ID.
        var reportedSize: SizeF? = null
        fun reportSize() {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || widget.width <= 0 || widget.height <= 0) return
            val currentDensity = activity.resources.displayMetrics.density
            val size = SizeF(widget.width / currentDensity, widget.height / currentDensity)
            if (size == reportedSize) return
            runCatching { widget.updateAppWidgetSize(Bundle(), listOf(size)) }
                .onSuccess { reportedSize = size }
        }
        widget.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> reportSize() }
        // Density can change while pixel bounds stay identical, so a bounds listener alone is insufficient.
        val globalLayout = android.view.ViewTreeObserver.OnGlobalLayoutListener { reportSize() }
        widget.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) {
                view.viewTreeObserver.addOnGlobalLayoutListener(globalLayout)
            }
            override fun onViewDetachedFromWindow(view: View) {
                if (view.viewTreeObserver.isAlive) view.viewTreeObserver.removeOnGlobalLayoutListener(globalLayout)
            }
        })
        if (widget.isAttachedToWindow) widget.viewTreeObserver.addOnGlobalLayoutListener(globalLayout)
    }

    private fun appLabel(info: AppWidgetProviderInfo): String = runCatching {
        activity.packageManager.getApplicationLabel(
            activity.packageManager.getApplicationInfo(info.provider.packageName, 0),
        ).toString()
    }.getOrDefault(info.provider.packageName)

    private fun savedIds(): List<Int> =
        prefs.getString(KEY_IDS, "").orEmpty().split(',').mapNotNull { it.toIntOrNull() }

    private fun save(ids: List<Int>) = prefs.edit().putString(KEY_IDS, ids.joinToString(",")).apply()

    companion object {
        const val PANEL = 0xFF18212C.toInt()
        private const val HOST_ID = 1024
        private const val REQUEST_BIND = 11
        private const val REQUEST_CONFIGURE = 12
        private const val KEY_IDS = "ids"
        private const val FIRST_REQUEST = 4096
        private const val LAST_REQUEST = 65535
        private const val KEY_LAST_REQUEST = "last_request"
        private const val KEY_PENDING_REQUEST = "pending_request"
        private const val KEY_PENDING_ID = "pending_id"
        private const val KEY_PENDING_PHASE = "pending_phase"
        private const val KEY_PENDING_PROVIDER = "pending_provider"
        private const val MIN_HEIGHT_DP = 140
    }
}
