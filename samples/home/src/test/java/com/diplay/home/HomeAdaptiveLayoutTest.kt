package com.diplay.home

import android.app.Activity
import android.content.res.Configuration
import android.graphics.drawable.GradientDrawable
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextClock
import android.widget.TextView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers
import java.io.File

internal fun descendants(root: View): List<View> = listOf(root) +
    if (root is ViewGroup) (0 until root.childCount).flatMap { descendants(root.getChildAt(it)) } else emptyList()

internal fun measureHome(activity: Activity, widthDp: Int, heightDp: Int): View {
    val root = activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0)
    val density = activity.resources.displayMetrics.density
    val w = (widthDp * density).toInt()
    val h = (heightDp * density).toInt()
    // changeDisplay may rebuild the configuration without the caller's locale/direction; an RTL
    // pass must survive the display change.
    val direction = activity.resources.configuration.layoutDirection
    // Resize the attached window too: a later traversal must not restore the old display bounds.
    org.robolectric.shadows.ShadowDisplayManager.changeDisplay(android.view.Display.DEFAULT_DISPLAY,
        "w${widthDp}dp-h${heightDp}dp-${activity.resources.displayMetrics.densityDpi}dpi")
    val config = Configuration(activity.resources.configuration).apply {
        screenWidthDp = widthDp
        screenHeightDp = heightDp
        if (layoutDirection != direction) {
            screenLayout = (screenLayout and Configuration.SCREENLAYOUT_LAYOUTDIR_MASK.inv()) or
                (if (direction == View.LAYOUT_DIRECTION_RTL) Configuration.SCREENLAYOUT_LAYOUTDIR_RTL
                else Configuration.SCREENLAYOUT_LAYOUTDIR_LTR)
        }
    }
    val windowConfig = ReflectionHelpers.getField<Any>(config, "windowConfiguration")
    ReflectionHelpers.callInstanceMethod<Void>(windowConfig, "setBounds",
        ReflectionHelpers.ClassParameter.from(android.graphics.Rect::class.java, android.graphics.Rect(0, 0, w, h)))
    @Suppress("DEPRECATION")
    activity.resources.updateConfiguration(config, activity.resources.displayMetrics)
    activity.window.setLayout(w, h)
    activity.window.decorView.requestLayout()
    shadowOf(android.os.Looper.getMainLooper()).idle()
    val decor = activity.window.decorView
    decor.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
    decor.layout(0, 0, w, h)
    shadowOf(android.os.Looper.getMainLooper()).idle()
    assertEquals("attached content width", w, root.width)
    assertTrue("attached content height", root.height > 0 && root.height <= h)
    val bounds = activity.getSystemService(android.view.WindowManager::class.java).currentWindowMetrics.bounds
    assertEquals("actual window width", w, bounds.width())
    assertEquals("actual window height", h, bounds.height())
    return root
}

internal fun assertControls(root: View) {
    val visible = descendants(root).filter { it.isShown }
    for (button in visible.filterIsInstance<TextView>().filter { it.isClickable && it.background is GradientDrawable }) {
        assertTrue("click area: ${button.text}", button.width > 0 && button.height > 0)
        assertTrue("text width: ${button.text}", button.layout != null && button.layout.width <= button.width)
        assertTrue("text height: ${button.text}", button.layout.height <= button.height)
        for (line in 0 until button.layout.lineCount) {
            assertEquals("no truncated text: ${button.text}", 0, button.layout.getEllipsisCount(line))
            assertTrue("line fits: ${button.text}", button.layout.getLineWidth(line) <= button.layout.width + 1f)
        }
        val parent = button.parent as View
        assertTrue("horizontal bounds: ${button.text}", button.left >= 0 && button.right <= parent.width)
    }
    visible.filterIsInstance<TextView>().filter { it.isClickable && it.background is GradientDrawable }
        .groupBy { it.parent }.values.filter { it.size > 1 }.forEach { row ->
            assertEquals("equal control heights", 1, row.map { it.height }.distinct().size)
        }
    val map = visible.filterIsInstance<DiPlayMapPanel>().single()
    assertTrue("map retains space", map.width > 0 && map.height > 0)
    assertTrue("map bounds", map.right <= (map.parent as View).width && map.bottom <= (map.parent as View).height)
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32, 36], qualifiers = "en-xhdpi", shadows = [WidgetBoardRecoveryTest.Host::class])
@LooperMode(LooperMode.Mode.PAUSED)
class HomeAdaptiveLayoutTest {
    @org.junit.Before fun clearWidgets() {
        RuntimeEnvironment.getApplication().getSharedPreferences("widgets", 0).edit().clear().commit()
        WidgetBoardRecoveryTest.Host.owned.clear()
        WidgetBoardRecoveryTest.Host.missingConfigure = false
    }
    @Test fun realWindowChangesKeepBoardMapEditingAndOverlayInPlace() {
        val controller = Robolectric.buildActivity(HomeActivity::class.java).setup().visible()
        val activity = controller.get()
        try {
            val board = ReflectionHelpers.getField<WidgetBoard>(activity, "board")
            val map = ReflectionHelpers.getField<DiPlayMapPanel>(activity, "mapPanel")
            val manager = AppWidgetManager.getInstance(activity)
            val info = AppWidgetProviderInfo().apply { provider = ComponentName(activity.packageName, "AdaptiveWidget") }
            shadowOf(manager).addInstalledProvider(info)
            shadowOf(manager).setAllowedToBindAppWidgets(true)
            val add = WidgetBoard::class.java.getDeclaredMethod("add", AppWidgetProviderInfo::class.java).apply { isAccessible = true }
            add.invoke(board, info)
            val hostedView = descendants(activity.window.decorView).filterIsInstance<android.appwidget.AppWidgetHostView>().single()
            info.configure = ComponentName(activity.packageName, "AdaptiveConfiguration")
            add.invoke(board, info)
            val prefs = activity.getSharedPreferences("widgets", 0)
            val pendingId = prefs.getInt("pending_id", -1)
            assertTrue(pendingId > 0)
            var root = measureHome(activity, 1280, 720)
            val content = (root as ViewGroup).getChildAt(0) as LinearLayout
            assertEquals(LinearLayout.HORIZONTAL, content.orientation)
            descendants(root).filterIsInstance<TextView>().first { it.text == activity.getString(R.string.home_edit) }.performClick()
            // Width-only change, no orientation/configuration callback.
            root = measureHome(activity, 360, 720)
            assertEquals(LinearLayout.VERTICAL, content.orientation)
            assertControls(root)
            assertTrue(board.editing)
            val config = Configuration(activity.resources.configuration).apply {
                fontScale = 1.5f
                setLayoutDirection(java.util.Locale("ar"))
            }
            @Suppress("DEPRECATION")
            activity.resources.updateConfiguration(config, activity.resources.displayMetrics)
            activity.onConfigurationChanged(config)
            root = measureHome(activity, 360, 800)
            assertEquals(View.LAYOUT_DIRECTION_RTL, content.layoutDirection)
            assertControls(root)
            descendants(root).filterIsInstance<TextView>().first { it.text == activity.getString(R.string.home_apps) }.performClick()
            measureHome(activity, 1280, 720)
            assertEquals(LinearLayout.HORIZONTAL, content.orientation)
            assertSame(board, ReflectionHelpers.getField(activity, "board"))
            assertSame(map, ReflectionHelpers.getField(activity, "mapPanel"))
            assertSame(hostedView, descendants(root).filterIsInstance<android.appwidget.AppWidgetHostView>().single())
            assertEquals(pendingId, prefs.getInt("pending_id", -1))
            assertTrue(board.editing)
            assertTrue(descendants(root).filterIsInstance<TextView>().first { it.text == activity.getString(R.string.home_close) }.isShown)
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun widgetSizeOptionsFollowWindowAndDensityWithoutReplacingViewOrId() {
        val controller = Robolectric.buildActivity(HomeActivity::class.java).setup().visible()
        val activity = controller.get()
        val originalConfig = Configuration(activity.resources.configuration)
        try {
            val board = ReflectionHelpers.getField<WidgetBoard>(activity, "board")
            val manager = AppWidgetManager.getInstance(activity)
            val info = AppWidgetProviderInfo().apply { provider = ComponentName(activity.packageName, "ResizingWidget") }
            shadowOf(manager).addInstalledProvider(info)
            shadowOf(manager).setAllowedToBindAppWidgets(true)
            WidgetBoard::class.java.getDeclaredMethod("add", AppWidgetProviderInfo::class.java)
                .apply { isAccessible = true }.invoke(board, info)
            val widget = descendants(activity.window.decorView).filterIsInstance<WidgetBoardRecoveryTest.SizedWidgetView>().single()
            val id = widget.appWidgetId
            assertTrue("host view exposes the allocated ID", id > 0)
            assertEquals(WidgetBoardRecoveryTest.Host.owned.single(), id)
            val owned = WidgetBoardRecoveryTest.Host.owned.toSet()
            val allocationCounter = WidgetBoardRecoveryTest.Host.next
            val ids = activity.getSharedPreferences("widgets", 0).getString("ids", "")
            fun verifyLatest() {
                widget.viewTreeObserver.dispatchOnGlobalLayout()
                val density = activity.resources.displayMetrics.density
                assertEquals(listOf(android.util.SizeF(widget.width / density, widget.height / density)), widget.sizeUpdates.last())
                assertEquals(widget.sizeUpdates.size, widget.optionUpdates.size)
                assertTrue(widget.optionUpdates.last().isEmpty)
                assertSame(board, ReflectionHelpers.getField(activity, "board"))
                assertSame(widget, descendants(activity.window.decorView).filterIsInstance<WidgetBoardRecoveryTest.SizedWidgetView>().single())
                assertEquals(id, widget.appWidgetId)
                assertEquals(owned, WidgetBoardRecoveryTest.Host.owned)
                assertEquals(allocationCounter, WidgetBoardRecoveryTest.Host.next)
                assertEquals(ids, activity.getSharedPreferences("widgets", 0).getString("ids", ""))
                val boundInfo = manager.getAppWidgetInfo(id)
                assertNotNull("provider remains bound to the same ID", boundInfo)
                assertEquals(info.provider, boundInfo!!.provider)
                assertEquals(info.configure, boundInfo.configure)
                assertEquals(info.minWidth, boundInfo.minWidth)
                assertEquals(info.minHeight, boundInfo.minHeight)
                @Suppress("DEPRECATION")
                val actualSizes = manager.getAppWidgetOptions(id).getParcelableArrayList<android.util.SizeF>(AppWidgetManager.OPTION_APPWIDGET_SIZES)
                // AppWidgetHostView accepts outer sizes, then removes framework host padding
                // before publishing OPTION_APPWIDGET_SIZES to the provider.
                val hostPadding = android.appwidget.AppWidgetHostView.getDefaultPaddingForWidget(activity, info.provider, null)
                val providerSizes = widget.sizeUpdates.last().map { size ->
                    android.util.SizeF(
                        maxOf(0f, size.width - (hostPadding.left + hostPadding.right) / density),
                        maxOf(0f, size.height - (hostPadding.top + hostPadding.bottom) / density),
                    )
                }
                assertEquals(providerSizes, actualSizes)
            }
            measureHome(activity, 1280, 720)
            verifyLatest()
            val wide = widget.sizeUpdates.last()
            val beforeNarrow = widget.sizeUpdates.size
            measureHome(activity, 360, 800)
            verifyLatest()
            assertTrue(widget.sizeUpdates.size > beforeNarrow)
            assertNotEquals(wide, widget.sizeUpdates.last())
            measureHome(activity, 1280, 720)
            verifyLatest()
            assertEquals(wide, widget.sizeUpdates.last())
            val beforeDuplicate = widget.sizeUpdates.size
            measureHome(activity, 1280, 720)
            verifyLatest()
            assertEquals(beforeDuplicate, widget.sizeUpdates.size)
            // Change density with unchanged pixel bounds: only the dp contract has changed.
            val densityConfig = Configuration(activity.resources.configuration).apply { densityDpi = 320 * 3 / 2 }
            @Suppress("DEPRECATION")
            activity.resources.updateConfiguration(densityConfig, activity.resources.displayMetrics)
            activity.onConfigurationChanged(densityConfig)
            val beforeDensity = widget.sizeUpdates.size
            val oldPixelWidth = widget.width
            val oldPixelHeight = widget.height
            verifyLatest()
            assertEquals(oldPixelWidth, widget.width)
            assertEquals(oldPixelHeight, widget.height)
            assertEquals(beforeDensity + 1, widget.sizeUpdates.size)
            // Then resize the actual window under the new density and settle attached traversals.
            measureHome(activity, 1280, 720)
            verifyLatest()
            val beforeZero = widget.sizeUpdates.size
            widget.layout(0, 0, 0, 0)
            widget.viewTreeObserver.dispatchOnGlobalLayout()
            assertEquals(beforeZero, widget.sizeUpdates.size)
            measureHome(activity, 360, 800)
            verifyLatest()
        } finally {
            @Suppress("DEPRECATION")
            activity.resources.updateConfiguration(originalConfig, activity.resources.displayMetrics)
            controller.pause().stop().destroy()
        }
    }

    @Test fun shortLandscapeWindowKeepsMapAndWidgetsUsable() {
        val controller = Robolectric.buildActivity(HomeActivity::class.java).setup().visible()
        try {
            val root = measureHome(controller.get(), 800, 360)
            assertControls(root)
            assertEquals(LinearLayout.HORIZONTAL, ((root as ViewGroup).getChildAt(0) as LinearLayout).orientation)
            val scroll = descendants(root).filterIsInstance<android.widget.ScrollView>().single()
            assertTrue("widget space", scroll.height > 0)
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun narrowHighDensityWindowWithDoubleFontKeepsControlsInside() {
        val app = RuntimeEnvironment.getApplication()
        @Suppress("DEPRECATION")
        app.resources.updateConfiguration(Configuration(app.resources.configuration).apply { fontScale = 2f }, app.resources.displayMetrics)
        val controller = Robolectric.buildActivity(HomeActivity::class.java).setup().visible()
        try { assertControls(measureHome(controller.get(), 320, 900)) }
        finally { controller.pause().stop().destroy() }
    }
}

/** Native Canvas snapshots verify RTL layout with fallback copy, not Arabic translations or Surface content. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32], qualifiers = "en-xhdpi", shadows = [WidgetBoardRecoveryTest.Host::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class HomeLayoutScreenshotsTest {
    @Test fun compactAndFullLargeFont() = capture(false)
    @Test fun compactAndFullRtlLargeFont() = capture(true)
    private fun capture(rtl: Boolean) {
        val app = RuntimeEnvironment.getApplication()
        @Suppress("DEPRECATION")
        app.resources.updateConfiguration(Configuration(app.resources.configuration).apply { fontScale = 1.5f }, app.resources.displayMetrics)
        app.getSharedPreferences("widgets", 0).edit().clear().commit()
        WidgetBoardRecoveryTest.Host.owned.clear()
        val controller = Robolectric.buildActivity(HomeActivity::class.java).setup().visible()
        try {
            val activity = controller.get()
            val board = ReflectionHelpers.getField<WidgetBoard>(activity, "board")
            val info = AppWidgetProviderInfo().apply {
                provider = ComponentName(activity.packageName, "ScreenshotWidget")
                minHeight = 140
            }
            val manager = AppWidgetManager.getInstance(activity)
            shadowOf(manager).addInstalledProvider(info)
            shadowOf(manager).setAllowedToBindAppWidgets(true)
            WidgetBoard::class.java.getDeclaredMethod("add", AppWidgetProviderInfo::class.java)
                .apply { isAccessible = true }.invoke(board, info)
            // Controlled placeholder; this test does not verify Surface rendering or service lifecycle.
            val mapPanel = ReflectionHelpers.getField<DiPlayMapPanel>(activity, "mapPanel")
            descendants(mapPanel).filterIsInstance<TextView>().forEach { it.text = "CarPlay map"; it.setPadding(0, 0, 0, 0) }
            if (rtl) {
                // A real RTL configuration, not a layoutDirection override on one view. Strings
                // stay English: there is no values-ar, so this verifies the fallback copy.
                val rtlConfig = Configuration(activity.resources.configuration).apply {
                    setLayoutDirection(java.util.Locale("ar"))
                }
                @Suppress("DEPRECATION")
                activity.resources.updateConfiguration(rtlConfig, activity.resources.displayMetrics)
                activity.onConfigurationChanged(rtlConfig)
            }
            for ((name, size) in listOf("compact" to (360 to 800), "full" to (1280 to 720))) {
                val root = measureHome(activity, size.first, size.second)
                descendants(root).filterIsInstance<TextClock>().forEachIndexed { index, clock ->
                    clock.format12Hour = if (index == 0) "'10:08'" else "'Friday, October 23'"
                    clock.format24Hour = clock.format12Hour
                }
                measureHome(activity, size.first, size.second)
                assertControls(root)
                // Prove the direction with positions, not with the file name: an RTL pass must
                // mirror the control rows and, in the full layout, the two columns.
                val content = (root as ViewGroup).getChildAt(0) as LinearLayout
                assertEquals("content direction",
                    if (rtl) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR, content.layoutDirection)
                val actions = descendants(root).filterIsInstance<TextView>()
                    .first { it.text == activity.getString(R.string.home_add) }.parent as ViewGroup
                assertEquals("widget actions mirrored", rtl,
                    actions.getChildAt(0).left > actions.getChildAt(actions.childCount - 1).left)
                if (content.orientation == LinearLayout.HORIZONTAL) {
                    assertEquals("columns mirrored", rtl,
                        content.getChildAt(0).left > content.getChildAt(1).left)
                }
                val bitmap = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
                root.draw(Canvas(bitmap))
                val target = File("build/reports/home-ui/${name}-${if (rtl) "rtl-fallback" else "ltr"}-font150.png")
                target.parentFile.mkdirs()
                target.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                bitmap.recycle()
            }
        } finally { controller.pause().stop().destroy() }
    }
}
