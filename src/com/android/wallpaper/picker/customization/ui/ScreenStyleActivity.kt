/*
 * Copyright (C) 2026 GraphiumOS
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.wallpaper.picker.customization.ui

import android.graphics.drawable.ColorDrawable
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import dagger.hilt.android.AndroidEntryPoint
import android.app.WallpaperColors
import android.app.WallpaperManager
import android.content.ContentUris
import android.content.Intent
import android.content.res.XmlResourceParser
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Message
import android.provider.MediaStore
import android.util.LruCache
import android.util.Size
import android.util.TypedValue
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.os.bundleOf
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.LinearSnapHelper
import androidx.recyclerview.widget.RecyclerView
import com.android.wallpaper.R
import com.android.wallpaper.model.Screen
import com.android.wallpaper.util.PreviewUtils
import com.android.wallpaper.util.SurfaceViewUtils
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.min

/**
 * The lock screen or home screen page of Wallpaper & style: Cancel and Apply at the top, the
 * wallpapers as a row of cards, and the options at the bottom. Each card that is on screen shows
 * the real preview of the screen over its wallpaper, made by SystemUI or the launcher. Cards that
 * scroll away give their preview back, so only the ones in view (the centre and the two beside it)
 * are alive at a time.
 */
@AndroidEntryPoint(AppCompatActivity::class)
class ScreenStyleActivity : Hilt_ScreenStyleActivity(), com.android.wallpaper.picker.AppbarFragment.AppbarFragmentHost {

    // The editor in the bottom sheet is a fragment that needs its host to say these
    override fun onUpArrowPressed() {
        onBackPressedDispatcher.onBackPressed()
    }

    override fun isUpArrowSupported() = true


    private class Wall(
        val key: String,
        val label: String,
        val source: Int,
        val resName: String? = null,
        val uri: Uri? = null,
    )

    private val isLock by lazy { intent.getStringExtra(EXTRA_SCREEN) != SCREEN_HOME }
    private val io = Executors.newFixedThreadPool(2)
    private val cache = object : LruCache<String, Bitmap>(12) {}

    private val allWalls = ArrayList<Wall>()
    private var walls = ArrayList<Wall>()
    private var filter = SOURCE_ALL
    private var pendingWall: Wall? = null

    private val previewUtils: PreviewUtils by lazy {
        if (isLock) {
            PreviewUtils(
                context = applicationContext,
                authority = getString(R.string.lock_screen_preview_provider_authority),
                screen = Screen.LOCK_SCREEN,
            )
        } else {
            PreviewUtils(
                context = applicationContext,
                authorityMetadataKey = getString(R.string.grid_control_metadata_name),
                screen = Screen.HOME_SCREEN,
            )
        }
    }

    private lateinit var cards: RecyclerView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        collectWalls()

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val night =
            (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
                android.content.res.Configuration.UI_MODE_NIGHT_YES
        val surface = getColor(if (night) android.R.color.system_neutral1_900 else android.R.color.system_neutral1_50)
        root.setBackgroundColor(surface)
        root.setOnApplyWindowInsetsListener { view, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsets.CONSUMED
        }

        // Top: Cancel at one corner, Apply at the other
        val top = FrameLayout(this)
        top.addView(
            pill(getString(android.R.string.cancel), false) { finish() },
            FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.START or Gravity.CENTER_VERTICAL)
                .apply { setMargins(dp(16), dp(8), 0, dp(8)) },
        )
        top.addView(
            text(getString(if (isLock) R.string.lock_screen_tab else R.string.home_screen_tab), 18f),
            FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER),
        )
        top.addView(
            pill(getString(R.string.apply_btn), true) { apply() },
            FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.END or Gravity.CENTER_VERTICAL)
                .apply { setMargins(0, dp(8), dp(16), dp(8)) },
        )
        root.addView(top, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // The cards take what is left
        cards = RecyclerView(this)
        cards.clipChildren = false
        cards.clipToPadding = false
        cards.overScrollMode = View.OVER_SCROLL_NEVER
        cards.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        cards.adapter = CardAdapter()
        LinearSnapHelper().attachToRecyclerView(cards)
        cards.addOnScrollListener(
            object : RecyclerView.OnScrollListener() {
                override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) = arrange()

                override fun onScrollStateChanged(rv: RecyclerView, newState: Int) {
                    if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                        pendingWall = walls.getOrNull(centerPosition())
                    }
                }
            }
        )
        cards.addOnLayoutChangeListener { _, l, t, r, b, oldL, oldT, oldR, oldB ->
            if (r - l != oldR - oldL || b - t != oldB - oldT) {
                // After this layout, so that the first and last card can sit in the middle
                cards.post {
                    // The cards are made again at the size they now have, with the sheet up or down
                    refitCards()
                    // Once more when the sheet has settled, in case the size was still moving
                    cards.postDelayed({ if (cards.paddingLeft != itemPad()) refitCards() }, 400)
                }
            }
            cards.post { arrange() }
        }
        root.addView(cards, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        // The feature buttons: the wallpapers are here; the rest are in the original editor
        val features = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        features.setPadding(dp(12), 0, dp(12), 0)
        val featureScroll = HorizontalScrollView(this)
        featureScroll.isHorizontalScrollBarEnabled = false
        featureScroll.addView(features)
        // The wallpapers are on this page; each of the others opens only its own options
        val names: List<Pair<Int, String?>> =
            if (isLock) {
                listOf(
                    R.string.wallpaper_style_wallpaper to "wallpaper",
                    R.string.wallpaper_style_clock to "clock",
                    R.string.wallpaper_style_colors to "colors",
                    R.string.wallpaper_style_cocoon to "cocoon",
                    R.string.wallpaper_style_shortcuts to "quick_affordances",
                    R.string.wallpaper_style_notifications to "lock_notifications",
                    R.string.wallpaper_style_more to "more_lock",
                )
            } else {
                listOf(
                    R.string.wallpaper_style_wallpaper to "wallpaper",
                    R.string.wallpaper_style_colors to "colors",
                    R.string.wallpaper_style_icons to "icons",
                    R.string.wallpaper_style_grid to "grid",
                )
            }
        names.forEachIndexed { index, (name, destination) ->
            features.addView(
                pill(getString(name), index == 0) { destination?.let { openOptions(it) } },
                LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { setMargins(dp(4), 0, dp(4), 0) },
            )
        }
        root.addView(
            featureScroll,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { setMargins(0, dp(4), 0, dp(12)) },
        )

        // The bottom sheet is a part of the page, between the cards and the buttons: when it comes
        // up from the bottom the cards get smaller and the buttons stay where they are
        sheetLayer = FrameLayout(this).apply { visibility = View.GONE }
        // The editor itself is kept out of sight (a point in size): only its options panel is taken
        // out of it, and put here
        val fragmentHost = FrameLayout(this).apply {
            id = R.id.fragment_container
            alpha = 0f
        }
        // Each touch that ends in the panel applies what was picked, so the previews follow it
        panelHost = object : FrameLayout(this) {
            override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
                val handled = super.dispatchTouchEvent(ev)
                if (ev.actionMasked == android.view.MotionEvent.ACTION_UP) {
                    postDelayed(
                        {
                            if (pressEditorApply()) {
                                rerenderPreviews(700)
                                // Applying closes the editor's panel, so it is opened again
                                postDelayed({ reopenSheet() }, 900)
                            }
                        },
                        300,
                    )
                }
                return handled
            }
        }
        cocoonPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(6), dp(16), dp(14))
        }
        cocoonScroll = android.widget.ScrollView(this).apply {
            visibility = View.GONE
            background = GradientDrawable().apply {
                cornerRadius = dp(32).toFloat()
                setColor(getColor(if (night()) android.R.color.system_neutral1_800 else android.R.color.system_neutral1_100))
            }
            addView(cocoonPanel)
        }
        sheetLayer.addView(panelHost, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { setMargins(dp(12), 0, dp(12), 0) })
        sheetLayer.addView(cocoonScroll, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { setMargins(dp(12), 0, dp(12), 0) })
        sheetLayer.addView(fragmentHost, FrameLayout.LayoutParams(1, 1))
        root.addView(sheetLayer, root.indexOfChild(cards) + 1, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        window.setBackgroundDrawable(ColorDrawable(surface))
        setContentView(root)

        // Back closes the sheet first
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (sheetLayer.visibility == View.VISIBLE) {
                        closeSheet()
                    } else {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                }
            },
        )
    }

    private lateinit var sheetLayer: FrameLayout
    private lateinit var cocoonPanel: LinearLayout
    private lateinit var panelHost: FrameLayout
    private lateinit var cocoonScroll: android.widget.ScrollView

    private fun showPanel(show: Boolean) {
        val v = if (show) View.VISIBLE else View.GONE
        cocoonPanel.visibility = v
        cocoonScroll.visibility = v
    }

    private fun cocoonValue(key: String, default: Int) =
        android.provider.Settings.Secure.getInt(contentResolver, key, default)

    /** Cocoon's options, built like the clock's panel: rows of choices that are changed on Apply. */
    private fun buildCocoonPanel() {
        cocoonPanel.removeAllViews()
        fun heading(label: Int) =
            cocoonPanel.addView(
                text(getString(label), 13f).apply { alpha = 0.7f; setPadding(0, dp(10), 0, dp(6)) }
            )
        fun choices(key: String, default: Int, options: List<Pair<Int, Int>>) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val scroll = HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                addView(row)
            }
            options.forEach { (label, value) ->
                row.addView(
                    pill(getString(label), cocoonValue(key, default) == value) {
                        // At once, so that the previews follow it
                        android.provider.Settings.Secure.putInt(contentResolver, key, value)
                        buildCocoonPanel()
                        rerenderPreviews(300)
                    },
                    LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { setMargins(0, 0, dp(8), 0) },
                )
            }
            cocoonPanel.addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        heading(R.string.cocoon_option_style)
        choices("cocoon_lockscreen_enabled", 1, listOf(R.string.wallpaper_style_cocoon_off to 0, R.string.cocoon_option_on to 1))
        heading(R.string.cocoon_option_motion)
        choices("cocoon_animation", 0, listOf(R.string.wallpaper_style_cocoon_water to 0, R.string.wallpaper_style_cocoon_simple to 1, R.string.wallpaper_style_cocoon_still to 2))
        heading(R.string.cocoon_option_content)
        choices("cocoon_content", 0, listOf(R.string.cocoon_content_phone to 0, R.string.cocoon_content_all to 1, R.string.cocoon_content_names to 2))
        heading(R.string.cocoon_option_feel)
        choices("cocoon_curves", 1, listOf(R.string.cocoon_option_curves_on to 1, R.string.cocoon_option_curves_off to 0))
        choices("cocoon_haptics", 1, listOf(R.string.cocoon_option_haptics_on to 1, R.string.cocoon_option_haptics_off to 0))
    }

    /** Takes the options panel out of the editor, once it has made it, and puts it in the sheet. */
    private fun adoptPanel(tries: Int = 0, firstSeen: Long = 0L) {
        val container = supportFragmentManager.findFragmentById(R.id.fragment_container)?.view
            ?.findViewById<ViewGroup>(R.id.customization_option_floating_sheet_container)
        val now = android.os.SystemClock.uptimeMillis()
        if (container != null && container.childCount > 0 && firstSeen != 0L && now - firstSeen < 900L) {
            // The editor is still moving the panel in; moving it out now would stop that half way
            sheetLayer.postDelayed({ adoptPanel(tries + 1, firstSeen) }, 100)
        } else if (container != null && container.childCount > 0 && firstSeen == 0L) {
            sheetLayer.postDelayed({ adoptPanel(tries + 1, now) }, 100)
        } else if (container != null && container.childCount > 0) {
            (container.parent as? ViewGroup)?.removeView(container)
            container.translationY = 0f
            container.alpha = 1f
            container.visibility = View.VISIBLE
            panelHost.removeAllViews()
            panelHost.addView(container, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            panelHost.minimumHeight = 0
        } else if (tries < 80) {
            sheetLayer.postDelayed({ adoptPanel(tries + 1) }, 50)
        }
    }

    /** Presses the editor's own Apply button, if there is something to apply. */
    private fun pressEditorApply(): Boolean {
        val apply = supportFragmentManager.findFragmentById(R.id.fragment_container)?.view
            ?.findViewById<View>(R.id.apply_button)
        if (apply == null || !apply.isEnabled) return false
        apply.performClick()
        return true
    }

    /** The previews are made again, with what was applied. */
    private fun rerenderPreviews(after: Long) {
        sheetLayer.postDelayed(
            {
                for (i in 0 until cards.childCount) {
                    (cards.getChildViewHolder(cards.getChildAt(i)) as? CardHolder)?.let {
                        it.releasePreview()
                        it.renderPreview()
                    }
                }
            },
            after,
        )
    }

    /** Shows the original editor (clock, Cocoon, shortcuts and the rest) in a bottom sheet. */
    /** Opens the same panel again, in place, after the editor closed it by applying. */
    private fun reopenSheet() {
        val kind = panelKind ?: return
        if (kind == "cocoon" || kind == "wallpaper" || sheetLayer.visibility != View.VISIBLE) return
        // The sheet keeps its height meanwhile, so the cards do not jump
        panelHost.minimumHeight = panelHost.height
        supportFragmentManager.findFragmentById(R.id.fragment_container)?.let {
            supportFragmentManager.beginTransaction().remove(it).commitNow()
        }
        panelHost.removeAllViews()
        viewModelStore.clear()
        openSheet(kind, animate = false)
    }

    private fun openSheet(destination: String, animate: Boolean = true) {
        panelKind = destination
        sheetLayer.visibility = View.VISIBLE
        if (animate) {
            sheetLayer.translationY = dp(160).toFloat()
            sheetLayer.alpha = 0f
            sheetLayer.animate().translationY(0f).alpha(1f).setDuration(220).start()
        }
        if (destination == "cocoon" || destination == "wallpaper") {
            // These have no panel in the original editor, so they have their own here
            showPanel(true)
            if (destination == "cocoon") buildCocoonPanel() else buildWallpaperPanel()
            return
        }
        showPanel(false)
        // The editor opens on this option, which it reads from the intent when it starts
        intent.putExtra(com.android.wallpaper.picker.customization.ui.viewmodel.CustomizationPickerViewModel2.KEY_DESTINATION, destination)
        supportFragmentManager
            .beginTransaction()
            .replace(
                R.id.fragment_container,
                CustomizationPickerFragment().apply {
                    arguments = Bundle().apply {
                        putString(KEY_OPEN_SCREEN, if (isLock) SCREEN_LOCK else SCREEN_HOME)
                        putBoolean(CustomizationPickerFragment.KEY_AFTER_ENTER_ANIMATION, true)
                    }
                },
            )
            .commit()
        adoptPanel()
    }

    private fun closeSheet() {
        supportFragmentManager.findFragmentById(R.id.fragment_container)?.let {
            supportFragmentManager.beginTransaction().remove(it).commit()
        }
        sheetLayer.visibility = View.GONE
        panelHost.removeAllViews()
        showPanel(false)
        // The next option starts the editor afresh
        viewModelStore.clear()
    }

    override fun onDestroy() {
        io.shutdownNow()
        super.onDestroy()
    }

    /** The clock, Cocoon and shortcuts are edited in the original editor, opened on this screen. */
    private fun openOptions(destination: String) {
        // The same button again puts the sheet away
        if (sheetLayer.visibility == View.VISIBLE && panelKind == destination) closeSheet() else openSheet(destination)
    }

    // ---- Wallpapers ----------------------------------------------------------------------

    private fun collectWalls() {
        allWalls.add(Wall("current", getString(R.string.wallpaper_style_current), SOURCE_CURRENT))
        try {
            val res = packageManager.getResourcesForApplication(GRAPHIUM_PACKAGE)
            val xml = res.getXml(res.getIdentifier("wallpapers", "xml", GRAPHIUM_PACKAGE))
            while (xml.next() != XmlResourceParser.END_DOCUMENT) {
                if (xml.eventType == XmlResourceParser.START_TAG && xml.name == "static-wallpaper") {
                    val id = xml.getAttributeValue(null, "id") ?: continue
                    allWalls.add(Wall("g:$id", id.removePrefix("wall_"), SOURCE_GRAPHIUM, resName = id))
                }
            }
        } catch (e: Exception) {
            // Without the Graphium wallpapers the list has only the other sources.
        }
        try {
            contentResolver
                .query(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    arrayOf(MediaStore.Images.Media._ID, MediaStore.Images.Media.DISPLAY_NAME),
                    null,
                    null,
                    "${MediaStore.Images.Media.DATE_ADDED} DESC",
                )
                ?.use { c ->
                    var n = 0
                    while (c.moveToNext() && n < MAX_DEVICE) {
                        val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, c.getLong(0))
                        allWalls.add(Wall("d:${c.getLong(0)}", c.getString(1) ?: "", SOURCE_DEVICE, uri = uri))
                        n++
                    }
                }
        } catch (e: Exception) {
            // No access to the pictures: only Graphium's wallpapers are offered.
        }
        applyFilter(SOURCE_ALL)
    }

    private fun applyFilter(source: Int) {
        filter = source
        walls = ArrayList(allWalls.filter { it.source == SOURCE_CURRENT || source == SOURCE_ALL || it.source == source })
        pendingWall = walls.firstOrNull()
        if (::cards.isInitialized) {
            cards.adapter?.notifyDataSetChanged()
            cards.scrollToPosition(0)
            cards.post { arrange() }
            if (panelKind == "wallpaper") buildWallpaperPanel()
        }
    }

    private var panelKind: String? = null

    /** Where the wallpapers come from, in the bottom sheet. */
    private fun buildWallpaperPanel() {
        cocoonPanel.removeAllViews()
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val scroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(row)
        }
        listOf(
            R.string.wallpaper_style_all to SOURCE_ALL,
            R.string.wallpaper_style_graphium to SOURCE_GRAPHIUM,
            R.string.wallpaper_style_device to SOURCE_DEVICE,
            R.string.wallpaper_style_browse to SOURCE_BROWSE,
        ).forEach { (label, source) ->
            row.addView(
                pill(getString(label), source == filter) {
                    if (source == SOURCE_BROWSE) browse() else applyFilter(source)
                },
                LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { setMargins(0, 0, dp(8), 0) },
            )
        }
        cocoonPanel.addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    private fun bitmapOf(wall: Wall, width: Int, height: Int): Bitmap? {
        return try {
            when (wall.source) {
                SOURCE_GRAPHIUM -> {
                    val res = packageManager.getResourcesForApplication(GRAPHIUM_PACKAGE)
                    val id = res.getIdentifier(wall.resName, "drawable", GRAPHIUM_PACKAGE)
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeResource(res, id, bounds)
                    var sample = 1
                    while (bounds.outWidth / (sample * 2) >= width) sample *= 2
                    BitmapFactory.decodeResource(res, id, BitmapFactory.Options().apply { inSampleSize = sample })
                }
                SOURCE_DEVICE ->
                    try {
                        contentResolver.loadThumbnail(wall.uri!!, Size(width, height), null)
                    } catch (e: Exception) {
                        ImageDecoder.decodeBitmap(ImageDecoder.createSource(contentResolver, wall.uri!!)) { d, info, _ ->
                            d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                            d.setTargetSampleSize((info.size.width / width).coerceAtLeast(1))
                        }
                    }
                else -> {
                    val manager = WallpaperManager.getInstance(this)
                    val flag = if (isLock) WallpaperManager.FLAG_LOCK else WallpaperManager.FLAG_SYSTEM
                    val own =
                        try {
                            manager.getWallpaperFile(flag)?.use {
                                BitmapFactory.decodeFileDescriptor(it.fileDescriptor, null,
                                    BitmapFactory.Options().apply { inSampleSize = 2 })
                            }
                        } catch (e: Exception) {
                            null
                        }
                    if (own != null) return own
                    val drawable = manager.drawable ?: return null
                    val bitmap = Bitmap.createBitmap(
                        drawable.intrinsicWidth.coerceAtLeast(1), drawable.intrinsicHeight.coerceAtLeast(1),
                        Bitmap.Config.ARGB_8888)
                    drawable.setBounds(0, 0, bitmap.width, bitmap.height)
                    drawable.draw(Canvas(bitmap))
                    bitmap
                }
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun fullBitmap(wall: Wall): Bitmap? =
        when (wall.source) {
            SOURCE_DEVICE ->
                try {
                    ImageDecoder.decodeBitmap(ImageDecoder.createSource(contentResolver, wall.uri!!)) { d, _, _ ->
                        d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    }
                } catch (e: Exception) {
                    null
                }
            else -> bitmapOf(wall, 2400, 4800)
        }

    private fun browse() {
        startActivityForResult(
            Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("image/*"),
            REQUEST_BROWSE,
        )
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        if (requestCode != REQUEST_BROWSE || resultCode != RESULT_OK || uri == null) return
        val wall = Wall("b:$uri", "", SOURCE_DEVICE, uri = uri)
        allWalls.add(1, wall)
        walls.add(1, wall)
        pendingWall = wall
        cards.adapter?.notifyDataSetChanged()
        cards.post {
            cards.smoothScrollToPosition(1)
            cards.post { arrange() }
        }
    }

    // ---- The cards ------------------------------------------------------------------------

    /**
     * One card: the wallpaper on one surface and the screen's preview on another above it. The
     * preview moves with the card. The cards in view and the ones about to slide in have a live
     * preview, so a new card is ready before it arrives; the others give theirs back.
     */
    private inner class CardHolder(item: FrameLayout, val frame: FrameLayout) : RecyclerView.ViewHolder(item) {
        val wallpaperSurface = SurfaceView(frame.context)
        val workspaceSurface = SurfaceView(frame.context)
        var key: String? = null
        var bitmap: Bitmap? = null
        var colors: WallpaperColors? = null
        private var callback: Message? = null
        private var alive = false
        private var generation = 0
        // All the surfaces of this window share one host token, and the lock screen keeps only
        // one preview for a token: each card has a token of its own.
        private val token = android.os.Binder()

        init {
            workspaceSurface.setZOrderMediaOverlay(true)
            wallpaperSurface.cornerRadius = dp(CORNER_RADIUS).toFloat()
            workspaceSurface.cornerRadius = dp(CORNER_RADIUS).toFloat()
            frame.addView(wallpaperSurface, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            frame.addView(workspaceSurface, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            wallpaperSurface.holder.addCallback(
                object : SurfaceHolder.Callback {
                    override fun surfaceCreated(holder: SurfaceHolder) = drawWallpaper()

                    override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, ht: Int) = drawWallpaper()

                    override fun surfaceDestroyed(holder: SurfaceHolder) {}
                }
            )
            workspaceSurface.holder.addCallback(
                object : SurfaceHolder.Callback {
                    override fun surfaceCreated(holder: SurfaceHolder) {}

                    // The size is known here; asking before it would render a preview of no size
                    override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, ht: Int) = renderPreview()

                    override fun surfaceDestroyed(holder: SurfaceHolder) = releasePreview()
                }
            )
        }

        fun drawWallpaper() {
            val image = bitmap ?: return
            val holder = wallpaperSurface.holder
            if (!holder.surface.isValid) return
            val canvas = holder.lockCanvas() ?: return
            try {
                val w = canvas.width.toFloat()
                val h = canvas.height.toFloat()
                val scale = maxOf(w / image.width, h / image.height)
                val matrix = Matrix().apply {
                    postScale(scale, scale)
                    postTranslate((w - image.width * scale) / 2f, (h - image.height * scale) / 2f)
                }
                canvas.drawColor(Color.DKGRAY)
                canvas.drawBitmap(image, matrix, Paint(Paint.FILTER_BITMAP_FLAG))
            } finally {
                holder.unlockCanvasAndPost(canvas)
            }
        }

        fun renderPreview() {
            // Asked for once the wallpaper is known (for its colours) and the surface has a size
            if (alive || colors == null || !previewUtils.supportsPreview()) return
            if (!workspaceSurface.holder.surface.isValid || workspaceSurface.holder.surfaceFrame.isEmpty) return
            alive = true
            val mine = ++generation
            val frameSize = workspaceSurface.holder.surfaceFrame
            val extras = bundleOf(
                SurfaceViewUtils.KEY_VIEW_WIDTH to frameSize.width(),
                SurfaceViewUtils.KEY_VIEW_HEIGHT to frameSize.height(),
            )
            extras.putParcelable(SurfaceViewUtils.KEY_WALLPAPER_COLORS, colors)
            extras.putBinder(SurfaceViewUtils.KEY_HOST_TOKEN, token)
            workspaceSurface.display?.let { extras.putInt(SurfaceViewUtils.KEY_DISPLAY_ID, it.displayId) }
            previewUtils.renderPreview(
                SurfaceViewUtils.createSurfaceViewRequest(workspaceSurface, extras),
                object : PreviewUtils.WorkspacePreviewCallback {
                    override fun onPreviewRendered(resultBundle: Bundle?) {
                        if (resultBundle == null) return
                        val surfacePackage = SurfaceViewUtils.getSurfacePackage(resultBundle)
                        if (!alive || mine != generation) {
                            // Recycled or asked again meanwhile: hand the preview back at once.
                            surfacePackage?.release()
                            previewUtils.cleanUp(SurfaceViewUtils.getCallback(resultBundle))
                            return
                        }
                        surfacePackage?.let { workspaceSurface.setChildSurfacePackage(it) }
                        callback = SurfaceViewUtils.getCallback(resultBundle)
                    }
                },
            )
        }

        fun releasePreview() {
            alive = false
            generation++
            previewUtils.cleanUp(callback)
            callback = null
        }
    }

    private fun cardSize(): Pair<Int, Int> {
        val metrics = resources.displayMetrics
        val aspect = metrics.heightPixels.toFloat() / metrics.widthPixels
        var width = (cards.width * CARD_WIDTH).toInt()
        var height = (width * aspect).toInt()
        val limit = (cards.height * CARD_HEIGHT).toInt()
        if (height > limit) {
            height = limit
            width = (height / aspect).toInt()
        }
        return width to height
    }

    private inner class CardAdapter : RecyclerView.Adapter<CardHolder>() {
        override fun getItemCount() = walls.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): CardHolder {
            val item = FrameLayout(parent.context)
            item.clipChildren = false
            val frame = FrameLayout(parent.context)
            item.addView(frame, FrameLayout.LayoutParams(0, 0, Gravity.CENTER))
            item.layoutParams = RecyclerView.LayoutParams(itemWidth(parent.width), MATCH_PARENT)
            return CardHolder(item, frame)
        }

        override fun onBindViewHolder(holder: CardHolder, position: Int) {
            val wall = walls[position]
            val (width, height) = cardSize()
            holder.frame.layoutParams = FrameLayout.LayoutParams(width, height, Gravity.CENTER)
            holder.key = wall.key
            holder.bitmap = cache.get(wall.key)
            holder.colors = holder.bitmap?.let { WallpaperColors.fromBitmap(it) }
            holder.drawWallpaper()
            holder.renderPreview()
            if (holder.bitmap == null) {
                io.execute {
                    val loaded = bitmapOf(wall, width, height) ?: return@execute
                    cache.put(wall.key, loaded)
                    runOnUiThread {
                        if (holder.key == wall.key) {
                            holder.bitmap = loaded
                            holder.colors = WallpaperColors.fromBitmap(loaded)
                            holder.drawWallpaper()
                            holder.renderPreview()
                        }
                    }
                }
            }
        }

        override fun onViewRecycled(holder: CardHolder) {
            // Gives the preview back to SystemUI or the launcher
            holder.releasePreview()
            holder.bitmap = null
            holder.colors = null
            holder.key = null
        }
    }

    /** A card and the margin after it: how far apart the cards sit. */
    private fun itemWidth(@Suppress("UNUSED_PARAMETER") total: Int) = cardSize().first + dp(CARD_MARGIN)

    private fun refitCards() {
        if (cards.width <= 0 || cards.height <= 0) return
        cards.setPadding(itemPad(), 0, itemPad(), 0)
        cards.adapter?.notifyDataSetChanged()
        cards.scrollToPosition(centerPosition().coerceAtLeast(0))
    }

    private fun itemPad() = ((cards.width - itemWidth(cards.width)) / 2).coerceAtLeast(0)

    /** The front card is a little bigger than the ones beside it. */
    private fun arrange() {
        val middle = cards.width / 2f
        for (i in 0 until cards.childCount) {
            val child = cards.getChildAt(i)
            val x = (child.left + child.right) / 2f - middle
            val distance = abs(x) / itemWidth(cards.width)
            val scale = 1f - SIDE_SHRINK * min(distance, 1f)
            child.pivotX = child.width / 2f
            child.pivotY = child.height / 2f
            child.scaleX = scale
            child.scaleY = scale
            // The centre card, the ones beside it and the one about to slide in have a live
            // preview; a card further away gives its preview back.
            (cards.getChildViewHolder(child) as? CardHolder)?.workspaceSurface?.visibility =
                if (distance <= LIVE_DISTANCE) View.VISIBLE else View.INVISIBLE
        }
    }

    private fun centerPosition(): Int {
        val middle = cards.width / 2f
        var best = RecyclerView.NO_POSITION
        var bestDistance = Float.MAX_VALUE
        for (i in 0 until cards.childCount) {
            val child = cards.getChildAt(i)
            val d = abs((child.left + child.right) / 2f - middle)
            if (d < bestDistance) {
                bestDistance = d
                best = cards.getChildAdapterPosition(child)
            }
        }
        return best
    }

    // ---- Apply -----------------------------------------------------------------------------

    private fun apply() {
        // What was picked in the editor's panel is applied with the rest
        val editorApplying = pressEditorApply()
        val wall = pendingWall
        val flag = if (isLock) WallpaperManager.FLAG_LOCK else WallpaperManager.FLAG_SYSTEM
        io.execute {
            var failed = false
            if (wall != null && wall.source != SOURCE_CURRENT) {
                val bitmap = fullBitmap(wall)
                if (bitmap == null) {
                    failed = true
                } else {
                    try {
                        WallpaperManager.getInstance(this).setBitmap(bitmap, null, true, flag)
                    } catch (e: Exception) {
                        failed = true
                    }
                }
            }
            runOnUiThread {
                if (failed) Toast.makeText(this, R.string.set_wallpaper_error_message, Toast.LENGTH_SHORT).show()
                if (editorApplying) window.decorView.postDelayed({ finish() }, 800) else finish()
            }
        }
    }

    // ---- Small helpers ----------------------------------------------------------------------

    private fun night() =
        (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private fun attr(id: Int): Int {
        val v = TypedValue()
        theme.resolveAttribute(id, v, true)
        return v.data
    }

    private fun text(value: String, size: Float) =
        TextView(this).apply {
            text = value
            textSize = size
            setTextColor(attr(android.R.attr.textColorPrimary))
        }

    private fun pill(label: String, filled: Boolean, onClick: () -> Unit): TextView =
        text(label, 15f).apply {
            setPadding(dp(18), dp(10), dp(18), dp(10))
            gravity = Gravity.CENTER
            background =
                GradientDrawable().apply {
                    cornerRadius = dp(24).toFloat()
                    setColor(if (filled) getColor(if (night()) android.R.color.system_accent1_200 else android.R.color.system_accent1_600) else Color.argb(32, 128, 128, 128))
                }
            if (filled) setTextColor(getColor(if (night()) android.R.color.system_accent1_900 else android.R.color.system_accent1_0))
            setOnClickListener { onClick() }
        }

    companion object {
        const val EXTRA_SCREEN = "screen"
        const val SCREEN_LOCK = "lock"
        const val SCREEN_HOME = "home"
        const val KEY_SKIP_SPLIT = "skip_split"
        const val KEY_OPEN_SCREEN = "open_screen"

        private const val GRAPHIUM_PACKAGE = "com.graphium.wallpapers"
        private const val SOURCE_ALL = 0
        private const val SOURCE_GRAPHIUM = 1
        private const val SOURCE_DEVICE = 2
        private const val SOURCE_CURRENT = 3
        private const val SOURCE_BROWSE = 4
        private const val REQUEST_BROWSE = 1
        private const val MAX_DEVICE = 60

        /** The width of a card, of the screen's, and the margin between cards, in dp. */
        private const val CARD_WIDTH = 0.62f
        private const val CARD_MARGIN = 16
        private const val CARD_HEIGHT = 0.98f
        private const val SIDE_SHRINK = 0.1f
        /** How many card widths away a card still has its preview ready (centre, 1 and 2 aside). */
        private const val LIVE_DISTANCE = 2.2f
        /** The corner radius of a card, in dp. */
        private const val CORNER_RADIUS = 40
    }
}
