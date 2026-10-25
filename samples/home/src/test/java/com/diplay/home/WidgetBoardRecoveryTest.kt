package com.diplay.home

import android.app.Activity
import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetHostView
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.LinearLayout
import org.junit.Assert.*
import org.junit.Before
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32, 36], shadows = [WidgetBoardRecoveryTest.Host::class])
class WidgetBoardRecoveryTest {
    /** A real, laid-out host view; record the provider-size API boundary without a remote provider. */
    class SizedWidgetView(context: Context, id: Int) : AppWidgetHostView(context) {
        val sizeUpdates = mutableListOf<List<android.util.SizeF>>()
        val optionUpdates = mutableListOf<Bundle>()
        init { org.robolectric.util.ReflectionHelpers.setField(this, "mAppWidgetId", id) }
        override fun updateAppWidgetSize(options: Bundle, sizes: List<android.util.SizeF>) {
            sizeUpdates += sizes.toList()
            optionUpdates += Bundle(options)
            super.updateAppWidgetSize(options, sizes)
        }
    }

    @Implements(AppWidgetHost::class)
    class Host {
        @Implementation fun allocateAppWidgetId(): Int = (++next).also { owned += it }
        @Implementation fun getAppWidgetIds(): IntArray = owned.toIntArray()
        @Implementation fun deleteAppWidgetId(id: Int) { deleted += id; owned -= id }
        @Implementation fun createView(context: Context, id: Int, info: AppWidgetProviderInfo): AppWidgetHostView = SizedWidgetView(context, id).apply {
            // Match AppWidgetHost.createView: Robolectric shadows getAppWidgetId()/Info,
            // so populating only the real mAppWidgetId field leaves callers seeing ID 0.
            setAppWidget(id, info)
            addView(android.widget.TextView(context).apply {
                text = "Widget preview"
                textSize = 20f
                setTextColor(android.graphics.Color.WHITE)
                gravity = android.view.Gravity.CENTER
            }, android.widget.FrameLayout.LayoutParams(-1, -1))
        }
        @Implementation fun startAppWidgetConfigureActivityForResult(activity: Activity, id: Int, flags: Int, request: Int, options: Bundle?) {
            val prefs = activity.getSharedPreferences("widgets", 0)
            assertEquals(id, prefs.getInt("pending_id", -1))
            assertEquals(12, prefs.getInt("pending_phase", -1))
            assertEquals(request, prefs.getInt("pending_request", -1))
            assertNotNull(prefs.getString("pending_provider", null))
            if (missingConfigure) throw android.content.ActivityNotFoundException()
            @Suppress("DEPRECATION")
            activity.startActivityForResult(Intent("test.CONFIGURE").putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id), request)
        }
        companion object {
            var next = 100
            var missingConfigure = false
            val owned = mutableSetOf<Int>()
            val deleted = mutableListOf<Int>()
        }
    }
    private lateinit var activity: Activity
    private lateinit var controller: org.robolectric.android.controller.ActivityController<Activity>
    private lateinit var manager: AppWidgetManager
    private lateinit var info: AppWidgetProviderInfo
    @Before fun prepare() {
        controller = Robolectric.buildActivity(Activity::class.java).setup()
        activity = controller.get()
        activity.getSharedPreferences("widgets", 0).edit().clear().commit()
        Host.owned.clear(); Host.deleted.clear(); Host.missingConfigure = false
        manager = AppWidgetManager.getInstance(activity)
        info = AppWidgetProviderInfo().apply {
            provider = ComponentName(activity.packageName, "TestWidget")
            configure = ComponentName(activity.packageName, "ConfigureWidget")
            minHeight = 140
        }
        shadowOf(manager).addInstalledProvider(info)
        shadowOf(manager).setAllowedToBindAppWidgets(true)
    }
    @After fun cleanup() { controller.pause().stop().destroy() }
    private fun board(column: LinearLayout = LinearLayout(activity)) = WidgetBoard(activity, column)
    private fun add(board: WidgetBoard) {
        WidgetBoard::class.java.getDeclaredMethod("add", AppWidgetProviderInfo::class.java).apply { isAccessible = true }.invoke(board, info)
    }
    private fun result(board: WidgetBoard, phase: Int, code: Int, data: Intent? = null) {
        val prefs = activity.getSharedPreferences("widgets", 0)
        val currentPhase = prefs.getInt("pending_phase", phase)
        val request = prefs.getInt("pending_request", prefs.getInt("last_request", 4096))
        deliver(board, if (phase == currentPhase) request else request - 1, code, data)
    }
    private fun deliver(board: WidgetBoard, request: Int, code: Int, data: Intent? = null) {
        // Reflection keeps this regression source compilable against the old two-argument API.
        WidgetBoard::class.java.getDeclaredMethod("onActivityResult", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Intent::class.java)
            .invoke(board, request, code, data)
    }
    private fun ids() = activity.getSharedPreferences("widgets", 0).getString("ids", "")

    @Test fun configurationSurvivesNewBoardWithoutBundleAndNullIntentCommitsOnlyOnce() {
        add(board())
        val id = Host.owned.single()
        val column = LinearLayout(activity)
        val restored = board(column)
        result(restored, 12, Activity.RESULT_OK)
        result(restored, 12, Activity.RESULT_OK)
        restored.restore(); restored.restore()
        assertEquals(id.toString(), ids())
        assertEquals(1, column.childCount)
        assertTrue(Host.deleted.isEmpty())
    }
    @Test fun mismatchedIdAndWrongPhaseCannotConsumeTransactionOrDeleteOtherId() {
        add(board())
        val id = Host.owned.single()
        val restored = board()
        Host.owned += id + 1 // Another allocation must never be touched by the returned Intent.
        result(restored, 11, Activity.RESULT_CANCELED)
        result(restored, 12, Activity.RESULT_OK, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id + 1))
        assertEquals("", ids())
        assertTrue(Host.deleted.isEmpty())
        result(restored, 12, Activity.RESULT_CANCELED)
        result(restored, 12, Activity.RESULT_CANCELED)
        assertEquals(listOf(id), Host.deleted)
    }
    @Test fun pendingTransactionIsNotOverwrittenBySecondAdd() {
        val board = board()
        add(board); add(board)
        assertEquals(1, Host.owned.size)
        result(board, 12, Activity.RESULT_OK)
        assertEquals(Host.owned.single().toString(), ids())
    }
    @Test fun bindingRecoveryCanAdvanceToConfigurationThenCommit() {
        shadowOf(manager).setAllowedToBindAppWidgets(false)
        add(board())
        val id = Host.owned.single()
        shadowOf(manager).setAllowedToBindAppWidgets(true)
        manager.bindAppWidgetIdIfAllowed(id, info.provider)
        val restored = board()
        result(restored, 11, Activity.RESULT_OK, Intent())
        assertEquals("", ids())
        result(board(), 12, Activity.RESULT_OK)
        assertEquals(id.toString(), ids())
    }
    @Test fun bindingCancellationAfterRecoveryReleasesOnlyOnce() {
        shadowOf(manager).setAllowedToBindAppWidgets(false)
        add(board())
        val id = Host.owned.single()
        val restored = board()
        result(restored, 11, Activity.RESULT_CANCELED)
        result(restored, 11, Activity.RESULT_CANCELED)
        assertEquals(listOf(id), Host.deleted)
    }
    @Test fun explicitRemovalAbandonsTransactionWithoutTrustingLateResult() {
        val board = board()
        add(board)
        val id = Host.owned.single()
        val oldRequest = activity.getSharedPreferences("widgets", 0).getInt("pending_request", -1)
        board.pick()
        val dialog = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
        dialog.listView.performItemClick(null, 0, 0)
        assertEquals(listOf(id), Host.deleted)
        add(board)
        deliver(board, oldRequest, Activity.RESULT_OK)
        assertEquals("", ids())
        result(board, 12, Activity.RESULT_OK)
        assertEquals(Host.owned.single().toString(), ids())
    }
    @Test fun lateNullIntentCannotCompleteANewerTransaction() {
        val board = board()
        add(board)
        val oldRequest = activity.getSharedPreferences("widgets", 0).getInt("pending_request", -1)
        result(board, 12, Activity.RESULT_CANCELED)
        add(board)
        deliver(board, oldRequest, Activity.RESULT_OK)
        assertEquals("", ids())
        assertEquals(1, Host.owned.size)
        result(board, 12, Activity.RESULT_OK)
        assertEquals(Host.owned.single().toString(), ids())
    }
    @Test fun idNoLongerOwnedByHostCannotBeCommittedOrDeleted() {
        add(board())
        val id = Host.owned.single()
        Host.owned.remove(id)
        result(board(), 12, Activity.RESULT_OK)
        assertEquals("", ids())
        assertTrue(Host.deleted.isEmpty())
        assertFalse(activity.getSharedPreferences("widgets", 0).contains("pending_id"))
    }
    @Test fun missingProviderEndsOnlyItsOwnTransaction() {
        add(board())
        val id = Host.owned.single()
        org.robolectric.util.ReflectionHelpers.getField<MutableMap<Int, Any>>(shadowOf(manager), "widgetInfos").remove(id)
        result(board(), 12, Activity.RESULT_OK)
        assertEquals(listOf(id), Host.deleted)
        assertEquals("", ids())
    }
    @Test fun missingConfigurationActivityKeepsExistingCommitFallback() {
        Host.missingConfigure = true
        val column = LinearLayout(activity)
        add(board(column))
        assertEquals(Host.owned.single().toString(), ids())
        assertEquals(1, column.childCount)
    }
    @Test fun directBindWithoutConfigurationStillCommits() {
        info.configure = null
        add(board())
        assertEquals(Host.owned.single().toString(), ids())
    }
}
