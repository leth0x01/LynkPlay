package com.diplay.home

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextClock
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback

/**
 * DiPlay Home: the live CarPlay map, any Android widgets and the app list on one screen. An
 * ordinary app, so it can be the home screen without BYD's system privileges; BYD's own home
 * stays installed and one button away.
 */
class HomeActivity : ComponentActivity() {
    private lateinit var mapPanel: DiPlayMapPanel
    private lateinit var board: WidgetBoard
    private lateinit var appsOverlay: View
    private lateinit var appsAdapter: AppsAdapter
    private lateinit var editButton: TextView
    private lateinit var content: LinearLayout
    private lateinit var left: LinearLayout
    private lateinit var right: LinearLayout
    private lateinit var clockRow: LinearLayout
    private lateinit var navigationRow: LinearLayout
    private lateinit var widgetActions: LinearLayout
    private lateinit var widgetTitle: TextView
    private var layoutKey: List<Int>? = null
    private val density get() = resources.displayMetrics.density

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        mapPanel = DiPlayMapPanel(this)
        val widgetColumn = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        board = WidgetBoard(this, widgetColumn)
        clockRow = clock()
        navigationRow = LinearLayout(this).apply {
            addView(pill(getString(R.string.home_apps)) { showApps(true) }, weighted())
            addView(pill("CarPlay") { mapPanel.openCarPlay() }, weighted())
            addView(pill(getString(R.string.home_byd_home)) { openBydHome() }, weighted())
        }
        left = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(clockRow)
            addView(AspectFrame(context, 8f / 3).apply { addView(mapPanel, FrameLayout.LayoutParams(-1, -1)) },
                LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(BLOCK_GAP_DP) })
            addView(navigationRow, LinearLayout.LayoutParams(-1, dp(NAV_HEIGHT_DP)).apply { topMargin = dp(BLOCK_GAP_DP) })
        }
        editButton = pill(getString(R.string.home_edit)) { setEditing(!board.editing) }
        widgetActions = LinearLayout(this).apply {
            addView(editButton, weighted())
            addView(pill(getString(R.string.home_add)) { board.pick() }, weighted())
        }
        widgetTitle = label(getString(R.string.home_widgets), 28f)
        right = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(widgetTitle, LinearLayout.LayoutParams(-1, -2))
            addView(widgetActions, LinearLayout.LayoutParams(-1, dp(CONTROL_HEIGHT_DP)).apply { topMargin = dp(CONTROL_GAP_DP) })
            addView(ScrollView(context).apply { addView(widgetColumn) },
                LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(BLOCK_GAP_DP) })
        }
        content = LinearLayout(this).apply {
            addView(this@HomeActivity.left)
            addView(this@HomeActivity.right)
        }
        appsAdapter = AppsAdapter(this)
        appsOverlay = appsScreen()
        setContentView(object : FrameLayout(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                applyWindowLayout(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.getSize(heightMeasureSpec))
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }.apply {
            setBackgroundColor(BACKGROUND)
            addView(content, FrameLayout.LayoutParams(-1, -1))
            addView(appsOverlay, FrameLayout.LayoutParams(-1, -1))
        })
        board.restore()
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    appsOverlay.visibility == View.VISIBLE -> showApps(false)
                    board.editing -> setEditing(false)
                    // Home has nowhere to go back to.
                }
            }
        })
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        layoutKey = null
        content.requestLayout()
    }

    /** Use the measured window, not orientation or the device's maximum display size. */
    private fun applyWindowLayout(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        val font = resources.configuration.fontScale.coerceAtLeast(1f)
        val key = listOf(width, height, resources.displayMetrics.densityDpi, (font * 100).toInt(), resources.configuration.layoutDirection)
        if (layoutKey == key) return
        layoutKey = key
        val shortWindow = height / density < SHORT_HEIGHT_DP
        val full = width > height && (width / density >= FULL_WIDTH_DP ||
            (shortWindow && width / density >= SHORT_FULL_WIDTH_DP))
        val padding = dp(if (full) FULL_PADDING_DP else COMPACT_PADDING_DP)
        content.setPaddingRelative(padding, padding, padding, padding)
        content.orientation = if (full) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        content.layoutDirection = resources.configuration.layoutDirection
        for (row in listOf(navigationRow, widgetActions)) {
            for (index in 0 until row.childCount) {
                (row.getChildAt(index) as TextView).setTextSize(TypedValue.COMPLEX_UNIT_SP, CONTROL_SP)
            }
        }
        // A label must never break mid-word: give every navigation pill a share of the row
        // proportional to its text, and stack the row when the texts no longer fit side by side.
        val pills = (0 until navigationRow.childCount).map { navigationRow.getChildAt(it) as TextView }
        val gap = dp(CONTROL_GAP_DP)
        val navRowWidth = if (full) (width - 2 * padding - dp(COLUMN_GAP_DP)) * 3 / 5 else width - 2 * padding
        val pillText = pills.map { it.paint.measureText(it.text.toString()) + dp(2) }
        val stackNav = pillText.sum() + gap * (pills.size - 1) > navRowWidth
        navigationRow.orientation = if (stackNav) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        pills.forEachIndexed { index, pill ->
            pill.layoutParams = LinearLayout.LayoutParams(
                if (stackNav) ViewGroup.LayoutParams.MATCH_PARENT else 0,
                if (stackNav) 0 else ViewGroup.LayoutParams.MATCH_PARENT,
                if (stackNav) 1f else pillText[index],
            ).apply {
                marginEnd = if (!stackNav && index < pills.size - 1) gap else 0
                bottomMargin = if (stackNav && index < pills.size - 1) gap else 0
            }
        }
        left.layoutParams = if (full) LinearLayout.LayoutParams(0, -1, 3f)
            else LinearLayout.LayoutParams(-1, 0, if (stackNav) 3f else 1f)
        right.layoutParams = if (full) LinearLayout.LayoutParams(0, -1, 2f).apply { marginStart = dp(COLUMN_GAP_DP) }
            else LinearLayout.LayoutParams(-1, 0, if (stackNav) 2f else 1f).apply { topMargin = dp(BLOCK_GAP_DP) }
        clockRow.orientation = if (full && !shortWindow) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        (clockRow.getChildAt(0) as TextClock).setTextSize(TypedValue.COMPLEX_UNIT_SP,
            if (shortWindow) SHORT_CLOCK_SP else CLOCK_SP)
        (clockRow.getChildAt(1) as TextClock).apply {
            visibility = if (shortWindow) View.GONE else View.VISIBLE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, DATE_SP)
            setPaddingRelative(if (full) dp(CONTROL_GAP_DP) else 0, 0, 0, 0)
        }
        widgetTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, TITLE_SP)
        navigationRow.layoutParams = (navigationRow.layoutParams as LinearLayout.LayoutParams).apply {
            this.height = if (stackNav)
                pills.size * dp((NAV_BUTTON_TEXT_DP * font).toInt() + NAV_BUTTON_PADDING_DP) + gap * (pills.size - 1)
                else dp((NAV_HEIGHT_DP * font).toInt())
        }
        widgetActions.layoutParams = (widgetActions.layoutParams as LinearLayout.LayoutParams).apply {
            this.height = dp((CONTROL_HEIGHT_DP * font).toInt())
        }
    }

    override fun onStart() {
        super.onStart()
        mapPanel.start()
        board.startListening()
    }

    override fun onStop() {
        mapPanel.stop()
        board.stopListening()
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // Home pressed while home is open: back to the main page.
        showApps(false)
        setEditing(false)
    }

    @Deprecated("Activity result API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        if (!board.onActivityResult(requestCode, resultCode, data)) super.onActivityResult(requestCode, resultCode, data)
    }

    private fun setEditing(editing: Boolean) {
        board.editing = editing
        editButton.setText(if (editing) R.string.home_done else R.string.home_edit)
    }

    private fun openBydHome() {
        val byd = Intent().setClassName(BYD_HOME_PACKAGE, BYD_HOME_ACTIVITY).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (runCatching { startActivity(byd) }.isFailure) {
            Toast.makeText(this, R.string.home_byd_unavailable, Toast.LENGTH_LONG).show()
        }
    }

    private fun showApps(show: Boolean) {
        if (show) appsAdapter.load()
        appsOverlay.visibility = if (show) View.VISIBLE else View.GONE
    }

    private fun appsScreen(): View = FrameLayout(this).apply {
        visibility = View.GONE
        setBackgroundColor(BACKGROUND)
        isClickable = true // keep taps from reaching the home page underneath
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(28), dp(24), dp(28), dp(24))
            addView(LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(label(getString(R.string.home_apps), 28f), LinearLayout.LayoutParams(0, -2, 1f))
                addView(pill(getString(R.string.home_close)) { showApps(false) }, LinearLayout.LayoutParams(dp(140), dp(56)))
            })
            addView(GridView(context).apply {
                numColumns = GridView.AUTO_FIT
                columnWidth = dp(150)
                verticalSpacing = dp(20)
                stretchMode = GridView.STRETCH_COLUMN_WIDTH
                adapter = appsAdapter
                setOnItemClickListener { _, _, position, _ ->
                    showApps(false)
                    runCatching { startActivity(appsAdapter.launchIntent(position)) }
                }
            }, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(24) })
        }, FrameLayout.LayoutParams(-1, -1))
    }

    private fun clock() = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.BOTTOM
        addView(TextClock(context).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 52f)
        })
        addView(TextClock(context).apply {
            val datePattern = android.text.format.DateFormat.getBestDateTimePattern(resources.configuration.locales[0], "EEEEdMMMM")
            format12Hour = datePattern
            format24Hour = datePattern
            setTextColor(MUTED)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            setPaddingRelative(dp(CONTROL_GAP_DP), 0, 0, 0)
        })
    }

    private fun label(text: String, size: Float) = TextView(this).apply {
        this.text = text
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
    }

    private fun pill(text: String, onClick: () -> Unit) = TextView(this).apply {
        this.text = text
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
        gravity = Gravity.CENTER
        background = GradientDrawable().apply { setColor(WidgetBoard.PANEL) }
        addOnLayoutChangeListener { view, _, _, _, _, _, _, _, _ ->
            (view.background as GradientDrawable).cornerRadius = view.height / 2f
        }
        setOnClickListener { onClick() }
    }

    private fun weighted() = LinearLayout.LayoutParams(0, -1, 1f).apply { marginEnd = dp(CONTROL_GAP_DP) }

    private fun dp(value: Int) = (value * density).toInt()

    private companion object {
        val BACKGROUND = Color.rgb(14, 19, 26)
        val MUTED = Color.rgb(150, 162, 178)
        const val FULL_WIDTH_DP = 840
        const val SHORT_FULL_WIDTH_DP = 600
        const val SHORT_HEIGHT_DP = 500
        const val CLOCK_SP = 52f
        const val SHORT_CLOCK_SP = 32f
        const val DATE_SP = 22f
        const val TITLE_SP = 28f
        const val CONTROL_SP = 20f
        const val FULL_PADDING_DP = 24
        const val COMPACT_PADDING_DP = 12
        const val COLUMN_GAP_DP = 28
        const val BLOCK_GAP_DP = 16
        const val CONTROL_GAP_DP = 12
        const val CONTROL_HEIGHT_DP = 56
        const val NAV_HEIGHT_DP = 72
        const val NAV_BUTTON_TEXT_DP = 24
        const val NAV_BUTTON_PADDING_DP = 20
        const val BYD_HOME_PACKAGE = "com.android.launcher3"
        const val BYD_HOME_ACTIVITY = "com.android.launcher3.home.MainActivity"
    }
}

/** Keeps its child at a fixed width:height ratio, as wide as it may be. */
class AspectFrame(context: Context, private val ratio: Float) : FrameLayout(context) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        var width = MeasureSpec.getSize(widthMeasureSpec)
        var height = (width / ratio).toInt()
        val maxHeight = MeasureSpec.getSize(heightMeasureSpec)
        if (MeasureSpec.getMode(heightMeasureSpec) != MeasureSpec.UNSPECIFIED && height > maxHeight) {
            height = maxHeight
            width = (height * ratio).toInt()
        }
        super.onMeasure(
            MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY),
        )
    }
}

/** Every app with a launcher entry, sorted by name. */
private class AppsAdapter(private val context: Context) : BaseAdapter() {
    private data class App(val label: String, val packageName: String, val activity: String, val icon: Drawable)

    private var apps = emptyList<App>()

    fun load() {
        Thread {
            val pm = context.packageManager
            val found = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
                .filter { it.activityInfo.packageName != context.packageName }
                .map { App(it.loadLabel(pm).toString(), it.activityInfo.packageName, it.activityInfo.name, it.loadIcon(pm)) }
                .sortedBy { it.label.lowercase() }
            (context as Activity).runOnUiThread {
                apps = found
                notifyDataSetChanged()
            }
        }.start()
    }

    fun launchIntent(position: Int): Intent = apps[position].let { app ->
        Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            .setClassName(app.packageName, app.activity)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
    }

    override fun getCount() = apps.size
    override fun getItem(position: Int): Any = apps[position]
    override fun getItemId(position: Int) = position.toLong()

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val density = context.resources.displayMetrics.density
        val cell = convertView as? LinearLayout ?: LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            addView(ImageView(context), LinearLayout.LayoutParams((72 * density).toInt(), (72 * density).toInt()))
            addView(TextView(context).apply {
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                gravity = Gravity.CENTER
                maxLines = 2
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = (8 * density).toInt() })
        }
        val app = apps[position]
        (cell.getChildAt(0) as ImageView).setImageDrawable(app.icon)
        (cell.getChildAt(1) as TextView).text = app.label
        return cell
    }
}
