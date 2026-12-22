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

import android.app.WallpaperColors
import android.app.WallpaperManager
import android.content.ContentUris
import android.content.Context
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
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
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
 * The wallpapers as a row of cards with the real preview of the lock screen or home screen over
 * each, and a row of sources under it. The preview moves with its card; the cards in view and the
 * ones about to slide in have theirs ready. It is used by Wallpaper & style in place of the
 * original pager of two previews.
 */
class LockPreviewCards(
    context: Context,
    private val isLock: Boolean,
    /** Asked to open the file browser; the picture comes back through [onBrowsed]. */
    private val onBrowse: () -> Unit,
    /**
     * Home screen only: binds a surface to the real launcher preview (the same one the original
     * editor used, kept in step with the grid, icon shape and colours as they are picked).
     */
    private val bindLive: ((Message?) -> Unit)? = null,
) : LinearLayout(context) {

    private class Wall(
        val key: String,
        val label: String,
        val source: Int,
        val resName: String? = null,
        val uri: Uri? = null,
    )

    private fun collectWalls() {
        allWalls.add(Wall("current", context.getString(R.string.wallpaper_style_current), SOURCE_CURRENT))
        try {
            val res = context.packageManager.getResourcesForApplication(GRAPHIUM_PACKAGE)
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
            context.contentResolver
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
        if (walls.size < 2 && source != SOURCE_ALL) {
            filter = SOURCE_ALL
            walls = ArrayList(allWalls)
        }
        pendingWall = walls.firstOrNull()
        if (cardsReady) {
            cards.adapter?.notifyDataSetChanged()
            cards.scrollToPosition(0)
            cards.post { arrange() }
            buildChips()
        }
    }

    private fun bitmapOf(wall: Wall, width: Int, height: Int): Bitmap? {
        return try {
            when (wall.source) {
                SOURCE_GRAPHIUM -> {
                    val res = context.packageManager.getResourcesForApplication(GRAPHIUM_PACKAGE)
                    val id = res.getIdentifier(wall.resName, "drawable", GRAPHIUM_PACKAGE)
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeResource(res, id, bounds)
                    var sample = 1
                    while (bounds.outWidth / (sample * 2) >= width) sample *= 2
                    BitmapFactory.decodeResource(res, id, BitmapFactory.Options().apply { inSampleSize = sample })
                }
                SOURCE_DEVICE ->
                    try {
                        context.contentResolver.loadThumbnail(wall.uri!!, Size(width, height), null)
                    } catch (e: Exception) {
                        ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, wall.uri!!)) { d, info, _ ->
                            d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                            d.setTargetSampleSize((info.size.width / width).coerceAtLeast(1))
                        }
                    }
                else -> {
                    val manager = WallpaperManager.getInstance(context)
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
                    ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, wall.uri!!)) { d, _, _ ->
                        d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    }
                } catch (e: Exception) {
                    null
                }
            else -> bitmapOf(wall, 2400, 4800)
        }

    // ---- The cards ------------------------------------------------------------------------

    /**
     * One card: the wallpaper on one surface and the screen's preview on another above it. The
     * preview moves with the card. The cards in view and the ones about to slide in have a live
     * preview, so a new card is ready before it arrives; the others give theirs back.
     */
    private inner class CardHolder(item: FrameLayout, val frame: FrameLayout) : RecyclerView.ViewHolder(item) {
        var key: String? = null
        var bitmap: Bitmap? = null
        var colors: WallpaperColors? = null

        private val image = ImageView(frame.context).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        private val clock = ImageView(frame.context).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        private val date = TextView(frame.context).apply {
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            text = java.text.SimpleDateFormat("EEE, MMM d", java.util.Locale.getDefault()).format(java.util.Date())
        }
        private val left = ImageView(frame.context)
        private val right = ImageView(frame.context)
        private val pillCircle = View(frame.context)
        private val pillTime = TextView(frame.context)
        private val pillName = TextView(frame.context)
        private val pillPause = TextView(frame.context)
        private val pill = LinearLayout(frame.context)
        private val home = FrameLayout(frame.context)

        init {
            val radius = dp(CORNER_RADIUS).toFloat()
            frame.clipToOutline = true
            frame.outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(view: View, outline: android.graphics.Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, radius)
                }
            }
            frame.setBackgroundColor(Color.DKGRAY)
            frame.addView(image, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            if (isLock) {
                frame.addView(clock, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER_HORIZONTAL or Gravity.TOP))
                frame.addView(date, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                // The demo of Cocoon: a timer
                pillCircle.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.WHITE)
                    setStroke(dp(2), Color.rgb(60, 110, 255))
                }
                pillTime.text = "04:30"
                pillTime.setTextColor(Color.WHITE)
                pillName.text = context.getString(R.string.wallpaper_style_cocoon_timer)
                pillName.setTextColor(Color.argb(190, 255, 255, 255))
                pillPause.text = "\u275A\u275A"
                pillPause.setTextColor(Color.rgb(90, 170, 255))
                val words = LinearLayout(frame.context).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(pillTime)
                    addView(pillName)
                }
                pill.orientation = LinearLayout.HORIZONTAL
                pill.gravity = Gravity.CENTER_VERTICAL
                pill.background = GradientDrawable().apply {
                    cornerRadius = dp(40).toFloat()
                    setColor(Color.argb(235, 12, 22, 48))
                }
                pill.addView(pillCircle)
                pill.addView(words)
                pill.addView(pillPause)
                frame.addView(pill, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
                for (button in listOf(left, right)) {
                    button.background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(Color.argb(235, 12, 22, 48))
                    }
                    button.setColorFilter(Color.WHITE)
                    button.scaleType = ImageView.ScaleType.FIT_CENTER
                    frame.addView(
                        button,
                        FrameLayout.LayoutParams(
                            WRAP_CONTENT,
                            WRAP_CONTENT,
                            Gravity.BOTTOM or (if (button === left) Gravity.START else Gravity.END),
                        ),
                    )
                }
            } else {
                // The home screen: the date, the grid of icons and a dock; made in layoutHome
                frame.addView(home, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            }
            frame.addOnLayoutChangeListener { _, l, t, r, b, _, _, _, _ -> sizeOverlay(r - l, b - t) }
        }

        /** Everything drawn over the wallpaper follows the size of the card. */
        fun sizeOverlay(w: Int, h: Int) {
            if (w <= 0 || h <= 0) return
            date.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, w * 0.05f)
            if (isLock) {
                layoutClock(w, h)
                val bottom = (h * 0.03f).toInt()
                val button = (w * 0.17f).toInt()
                val pad = (w * 0.025f).toInt()
                for ((view, start) in listOf(left to true, right to false)) {
                    (view.layoutParams as FrameLayout.LayoutParams).apply {
                        width = button
                        height = button
                        gravity = Gravity.BOTTOM or (if (start) Gravity.START else Gravity.END)
                        bottomMargin = bottom
                        marginStart = (w * 0.05f).toInt()
                        marginEnd = (w * 0.05f).toInt()
                        view.layoutParams = this
                    }
                    view.setPadding(pad, pad, pad, pad)
                }
                (pill.layoutParams as FrameLayout.LayoutParams).bottomMargin = bottom
                pill.setPadding((w * 0.025f).toInt(), (w * 0.02f).toInt(), (w * 0.05f).toInt(), (w * 0.02f).toInt())
                (pillCircle.layoutParams ?: LinearLayout.LayoutParams(0, 0)).let {
                    it.width = (w * 0.11f).toInt()
                    it.height = (w * 0.11f).toInt()
                    pillCircle.layoutParams = it
                }
                (pillTime.parent as View).setPadding((w * 0.03f).toInt(), 0, (w * 0.05f).toInt(), 0)
                pillTime.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, w * 0.045f)
                pillName.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, w * 0.034f)
                pillPause.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, w * 0.035f)
            } else {
                // Views added while the row is being laid out are laid out in the next pass
                frame.post { layoutHome(w, h) }
            }
        }

        /** The home screen as the launcher draws it: the date, a grid of icons, the dock. */
        private fun layoutHome(w: Int, h: Int) {
            if (isLock || w <= 0 || h <= 0) return
            home.removeAllViews()
            val columns = LockPreviewState.gridColumns
            val rows = LockPreviewState.gridRows
            val round = LockPreviewState.iconRoundness
            fun icon(size: Int, x: Int, y: Int, color: Int) {
                val view = View(frame.context)
                view.background = GradientDrawable().apply {
                    cornerRadius = size * round
                    setColor(color)
                }
                home.addView(view, FrameLayout.LayoutParams(size, size).apply {
                    leftMargin = x
                    topMargin = y
                })
            }
            // The date, in a pill, at the top
            val pill = TextView(frame.context).apply {
                text = date.text
                setTextColor(Color.WHITE)
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, w * 0.05f)
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    cornerRadius = dp(40).toFloat()
                    setColor(Color.argb(200, 20, 20, 24))
                }
                setPadding((w * 0.06f).toInt(), (w * 0.03f).toInt(), (w * 0.06f).toInt(), (w * 0.03f).toInt())
            }
            home.addView(pill, FrameLayout.LayoutParams(w - (w * 0.1f).toInt(), WRAP_CONTENT).apply {
                leftMargin = (w * 0.05f).toInt()
                topMargin = (h * 0.07f).toInt()
            })
            // The grid fills the middle: each cell is as wide as the card over the columns
            val cell = w / columns
            val size = (cell * 0.62f).toInt()
            val top = (h * 0.17f).toInt()
            val rowHeight = ((h * 0.64f) / rows).toInt().coerceAtLeast(size)
            val tint = Color.argb(235, 228, 232, 255)
            for (r in 0 until rows) {
                for (c in 0 until columns) {
                    // A few places stay empty, as on a real home screen
                    if (r * columns + c >= rows * columns - columns / 2 && r == rows - 1) continue
                    icon(size, c * cell + (cell - size) / 2, top + r * rowHeight, tint)
                }
            }
            // The dock: four icons on a bar at the bottom
            val barHeight = (size * 1.4f).toInt()
            val bar = View(frame.context).apply {
                background = GradientDrawable().apply {
                    cornerRadius = barHeight / 2f
                    setColor(Color.argb(110, 255, 255, 255))
                }
            }
            home.addView(bar, FrameLayout.LayoutParams(w - (w * 0.08f).toInt(), barHeight).apply {
                leftMargin = (w * 0.04f).toInt()
                topMargin = h - barHeight - (h * 0.03f).toInt()
            })
            val dockCell = (w - w * 0.08f).toInt() / 4
            for (c in 0 until 4) {
                icon(size, (w * 0.04f).toInt() + c * dockCell + (dockCell - size) / 2, h - barHeight - (h * 0.03f).toInt() + (barHeight - size) / 2, tint)
            }
            home.requestLayout()
        }

        /**
         * The large clock is in the middle, big, with the date under it; the small one is in the
         * top left corner, with margins, and the date under it.
         */
        private fun layoutClock(w: Int, h: Int) {
            if (!isLock || w <= 0 || h <= 0) return
            val large = LockPreviewState.clockLarge
            // As on the lock screen: the large clock is about half as wide as the screen and a
            // third as high, from a quarter down, with the date in a chip about three quarters down;
            // the small clock is in the top left, with the date beside it
            val side = (w * (if (large) 0.80f else 0.30f)).toInt()
            val top = if (large) (h * 0.20f).toInt() else (h * 0.06f).toInt()
            val start = if (large) 0 else (w * 0.07f).toInt()
            (clock.layoutParams as? FrameLayout.LayoutParams)?.let {
                it.width = side
                it.height = side
                it.gravity = if (large) Gravity.CENTER_HORIZONTAL or Gravity.TOP else Gravity.START or Gravity.TOP
                it.topMargin = top
                it.marginStart = start
                clock.layoutParams = it
            }
            (date.layoutParams as? FrameLayout.LayoutParams)?.let {
                if (large) {
                    it.topMargin = (h * 0.715f).toInt()
                    it.marginStart = 0
                    it.gravity = Gravity.CENTER_HORIZONTAL or Gravity.TOP
                    it.width = WRAP_CONTENT
                } else {
                    // Beside the clock, in the middle of its height
                    it.topMargin = top + (side * 0.35f).toInt()
                    it.marginStart = start + side + (w * 0.04f).toInt()
                    it.gravity = Gravity.START or Gravity.TOP
                    it.width = WRAP_CONTENT
                }
                date.layoutParams = it
            }
            date.gravity = Gravity.CENTER
            date.background = if (large) {
                GradientDrawable().apply {
                    cornerRadius = dp(40).toFloat()
                    setColor(Color.argb(70, 255, 255, 255))
                }
            } else {
                null
            }
            val chipPad = if (large) (w * 0.04f).toInt() else 0
            date.setPadding(chipPad * 2, chipPad, chipPad * 2, chipPad)
        }

        fun showDrawn(shown: Boolean) {
            home.visibility = if (shown) View.VISIBLE else View.INVISIBLE
        }

        fun drawWallpaper() {
            image.setImageBitmap(bitmap)
        }

        /** The clock and shortcuts as they are picked now. */
        fun renderPreview() {
            if (!isLock) {
                frame.post { layoutHome(frame.width, frame.height) }
                return
            }
            clock.setImageDrawable(LockPreviewState.clock?.constantState?.newDrawable()?.mutate() ?: LockPreviewState.clock)
            // The colour the clock was given
            val tint = LockPreviewState.clockColor
            if (tint != null) clock.setColorFilter(tint, android.graphics.PorterDuff.Mode.SRC_ATOP) else clock.clearColorFilter()
            layoutClock(frame.width, frame.height)
            for ((view, icon) in listOf(left to LockPreviewState.leftShortcut, right to LockPreviewState.rightShortcut)) {
                view.visibility = if (icon == null) View.INVISIBLE else View.VISIBLE
                view.setImageDrawable(icon)
            }
        }

        fun refreshPreview() = renderPreview()

        fun releasePreview() {}
    }

    private fun cardSize(): Pair<Int, Int> {
        val metrics = context.resources.displayMetrics
        val aspect = metrics.heightPixels.toFloat() / metrics.widthPixels
        var width = (cards.width * CARD_WIDTH).toInt()
        var height = (width * aspect).toInt()
        // The card has one size, whichever tab is open (the Wallpaper tab's size at the start); a
        // smaller space only makes it smaller than that
        val fixed = (metrics.heightPixels * FIXED_CARD_HEIGHT).toInt()
        val limit = minOf((cards.height * CARD_HEIGHT).toInt(), fixed)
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
            // The overlay is sized now, not only when the card has been laid out
            holder.sizeOverlay(width, height)
            // The row item is as wide as a card now is, which may be less than when it was made
            holder.itemView.layoutParams = RecyclerView.LayoutParams(itemWidth(cards.width), MATCH_PARENT)
            holder.key = wall.key
            holder.bitmap = cache.get(wall.key)
            holder.colors = holder.bitmap?.let { WallpaperColors.fromBitmap(it) }
            holder.drawWallpaper()
            holder.renderPreview()
            if (holder.bitmap == null) {
                io.execute {
                    val loaded = bitmapOf(wall, width, height) ?: return@execute
                    cache.put(wall.key, loaded)
                    post {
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
        // The side padding that puts the first and last card in the middle follows the size
        if (cards.width > 0 && cards.height > 0 && abs(cards.paddingLeft - itemPad()) > 2) {
            cards.post { refitCards() }
        }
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
        }
        placeLive()
    }

    /** The real home screen over the middle card: as big as it, and only while nothing slides. */
    private fun placeLive() {
        if (bindLive == null) return
        val (width, height) = cardSize()
        val params = live.layoutParams as FrameLayout.LayoutParams
        if (params.width != width || params.height != height) {
            params.width = width
            params.height = height
            live.layoutParams = params
        }
        val show = !scrolling && width > 0 && height > 0 && cards.childCount > 0
        // Kept alive while sliding (only see-through): taking it away and making it again costs GPU
        if (width > 0 && height > 0 && live.visibility != View.VISIBLE) live.visibility = View.VISIBLE
        live.alpha = if (show) 1f else 0f
        // The drawn grid of the middle card is not shown under the real one
        for (i in 0 until cards.childCount) {
            val holder = cards.getChildViewHolder(cards.getChildAt(i)) as? CardHolder ?: continue
            val centre = abs((cards.getChildAt(i).left + cards.getChildAt(i).right) / 2f - cards.width / 2f) < 4 * resources.displayMetrics.density
            holder.showDrawn(!(show && centre))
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


    private val io = Executors.newFixedThreadPool(2)
    private val cache = object : LruCache<String, Bitmap>(12) {}
    private val allWalls = ArrayList<Wall>()
    private var walls = ArrayList<Wall>()
    private var filter = SOURCE_ALL
    private var pendingWall: Wall? = null
    private var appliedWall: Wall? = null
    private var cardsReady = false
    private val chips = LinearLayout(context).apply { orientation = HORIZONTAL }
    // Declared before the init block, which builds the card of sources while it runs
    private val sourceThumbs = HashMap<Int, Bitmap>()
    private val chipScroll = HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled = false
        addView(chips)
    }

    private val previewUtils: PreviewUtils by lazy {
        if (isLock) {
            PreviewUtils(
                context = context.applicationContext,
                authority = context.getString(R.string.lock_screen_preview_provider_authority),
                screen = Screen.LOCK_SCREEN,
            )
        } else {
            PreviewUtils(
                context = context.applicationContext,
                authorityMetadataKey = context.getString(R.string.grid_control_metadata_name),
                screen = Screen.HOME_SCREEN,
            )
        }
    }

    private val cards = RecyclerView(context)
    private val live = SurfaceView(context)
    private val liveToken = android.os.Binder()
    private var liveCallback: Message? = null
    private var liveAlive = false
    private var liveWidth = 0
    private var liveHeight = 0
    private var liveGeneration = 0
    private var liveCheck: Runnable? = null

    private fun renderLive(w: Int, h: Int) {
        if (liveAlive || !previewUtils.supportsPreview()) return
        liveAlive = true
        liveWidth = w
        liveHeight = h
        val mine = ++liveGeneration
        val extras = bundleOf(
            SurfaceViewUtils.KEY_VIEW_WIDTH to w,
            SurfaceViewUtils.KEY_VIEW_HEIGHT to h,
        )
        extras.putBinder(SurfaceViewUtils.KEY_HOST_TOKEN, liveToken)
        live.display?.let { extras.putInt(SurfaceViewUtils.KEY_DISPLAY_ID, it.displayId) }
        previewUtils.renderPreview(
            SurfaceViewUtils.createSurfaceViewRequest(live, extras),
            object : PreviewUtils.WorkspacePreviewCallback {
                override fun onPreviewRendered(resultBundle: Bundle?) {
                    if (resultBundle == null) return
                    val surfacePackage = SurfaceViewUtils.getSurfacePackage(resultBundle)
                    if (!liveAlive || mine != liveGeneration) {
                        surfacePackage?.release()
                        previewUtils.cleanUp(SurfaceViewUtils.getCallback(resultBundle))
                        return
                    }
                    surfacePackage?.let { live.setChildSurfacePackage(it) }
                    liveCallback = SurfaceViewUtils.getCallback(resultBundle)
                    // The editor now keeps it in step with the grid, icon and colour picks
                    bindLive?.invoke(liveCallback)
                }
            },
        )
    }

    private fun releaseLive() {
        liveAlive = false
        liveGeneration++
        bindLive?.invoke(null)
        previewUtils.cleanUp(liveCallback)
        liveCallback = null
    }
    private var scrolling = false

    /** A clock or a shortcut was picked: the cards in view show it. */
    private val follow = Runnable {
        for (i in 0 until cards.childCount) {
            (cards.getChildViewHolder(cards.getChildAt(i)) as? CardHolder)?.renderPreview()
        }
    }

    init {
        orientation = VERTICAL
        LockPreviewState.addListener(follow)
        cards.clipChildren = false
        cards.clipToPadding = false
        cards.overScrollMode = OVER_SCROLL_NEVER
        cards.layoutManager = LinearLayoutManager(context, LinearLayoutManager.HORIZONTAL, false)
        cards.adapter = CardAdapter()
        LinearSnapHelper().attachToRecyclerView(cards)
        cards.addOnScrollListener(
            object : RecyclerView.OnScrollListener() {
                override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) = arrange()

                override fun onScrollStateChanged(rv: RecyclerView, newState: Int) {
                    scrolling = newState != RecyclerView.SCROLL_STATE_IDLE
                    if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                        pendingWall = walls.getOrNull(centerPosition())
                    }
                    placeLive()
                }
            }
        )
        cards.addOnLayoutChangeListener { _, l, t, r, b, oldL, oldT, oldR, oldB ->
            if (r - l != oldR - oldL || b - t != oldB - oldT) {
                cards.post {
                    refitCards()
                    cards.postDelayed({ if (cards.paddingLeft != itemPad()) refitCards() }, 400)
                }
            }
            cards.post { arrange() }
        }
        // The real home screen sits over the card in the middle, when the slider is at rest
        val body = FrameLayout(context)
        body.addView(cards, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        bindLive?.let { bind ->
            // Over the window and see-through, so the card's wallpaper shows under the home screen
            live.setZOrderOnTop(true)
            live.holder.setFormat(android.graphics.PixelFormat.TRANSLUCENT)
            live.cornerRadius = dp(CORNER_RADIUS).toFloat()
            live.visibility = View.INVISIBLE
            body.addView(live, FrameLayout.LayoutParams(0, 0, Gravity.CENTER))
            live.holder.addCallback(
                object : SurfaceHolder.Callback {
                    override fun surfaceCreated(holder: SurfaceHolder) {}

                    // The size is known here, so the preview is made for exactly this size
                    override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, ht: Int) {
                        if (w <= 0 || ht <= 0) return
                        // A panel sliding changes the size a little at every step: the real home screen
                        // is made again only when the size has really changed and stopped changing
                        liveCheck?.let { live.removeCallbacks(it) }
                        if (liveAlive && (abs(w - liveWidth) > liveWidth * 0.04f || abs(ht - liveHeight) > liveHeight * 0.04f)) {
                            val check = Runnable {
                                val now = live.holder.surfaceFrame
                                if (liveAlive && (abs(now.width() - liveWidth) > liveWidth * 0.04f ||
                                        abs(now.height() - liveHeight) > liveHeight * 0.04f)) {
                                    releaseLive()
                                    renderLive(now.width(), now.height())
                                }
                            }
                            liveCheck = check
                            live.postDelayed(check, 500)
                        }
                        renderLive(w, ht)
                    }

                    override fun surfaceDestroyed(holder: SurfaceHolder) = releaseLive()
                }
            )
        }
        addView(body, LayoutParams(MATCH_PARENT, 0, 1f))
        cardsReady = true
        collectWalls()
        buildChips()
    }

    private fun dp(value: Int) = (value * context.resources.displayMetrics.density).toInt()

    /**
     * Where the wallpapers come from, as a card: Graphium and Device, each with a picture of its
     * first wallpaper and how many there are, and a Browse… entry for the file browser.
     */
    private fun buildChips() {
        chips.removeAllViews()
        val sources = listOf(
            Triple(SOURCE_GRAPHIUM, context.getString(R.string.wallpaper_style_graphium), allWalls.count { it.source == SOURCE_GRAPHIUM }),
            Triple(SOURCE_DEVICE, context.getString(R.string.wallpaper_style_device), allWalls.count { it.source == SOURCE_DEVICE }),
            Triple(SOURCE_BROWSE, context.getString(R.string.wallpaper_style_browse), -1),
        )
        // A source without wallpapers is not offered (the file browser always is)
        sources.filter { it.third != 0 }.forEach { (source, title, count) ->
            val picture = android.widget.ImageView(context).apply {
                scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
                clipToOutline = true
                outlineProvider = object : android.view.ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: android.graphics.Outline) {
                        outline.setRoundRect(0, 0, view.width, view.height, dp(14).toFloat())
                    }
                }
                setBackgroundColor(Color.argb(60, 128, 128, 128))
                if (source == SOURCE_BROWSE) {
                    setImageResource(android.R.drawable.ic_menu_gallery)
                    scaleType = android.widget.ImageView.ScaleType.CENTER
                } else {
                    sourceThumbs[source]?.let { setImageBitmap(it) }
                        ?: allWalls.firstOrNull { it.source == source }?.let { first ->
                            io.execute {
                                val thumb = bitmapOf(first, 160, 160) ?: return@execute
                                sourceThumbs[source] = thumb
                                post { setImageBitmap(thumb) }
                            }
                        }
                }
            }
            val words = LinearLayout(context).apply {
                orientation = VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                addView(TextView(context).apply {
                    text = title
                    textSize = 15f
                    setTextColor(Color.WHITE)
                })
                // Browse has no count, but keeps the line so the cards are as high as each other
                run {
                    addView(TextView(context).apply {
                        text = if (count >= 0) context.resources.getQuantityString(R.plurals.wallpaper_style_count, count, count) else " "
                        textSize = 12f
                        setTextColor(Color.argb(190, 255, 255, 255))
                    })
                }
            }
            val entry = LinearLayout(context).apply {
                // The picture over its words
                orientation = VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(10), dp(8), dp(10), dp(8))
                background = GradientDrawable().apply {
                    cornerRadius = dp(22).toFloat()
                    setColor(if (source == filter) Color.argb(120, 120, 180, 255) else Color.argb(45, 128, 128, 128))
                }
                addView(picture, LayoutParams(dp(64), dp(64)))
                addView(words, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(4) })
                setOnClickListener {
                    if (source == SOURCE_BROWSE) onBrowse()
                    // The same source again goes back to all of them
                    else applyFilter(if (source == filter) SOURCE_ALL else source)
                }
            }
            chips.addView(entry, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { setMargins(dp(5), 0, dp(5), 0) })
        }
    }

    /** Shows or hides the card of wallpaper sources. */
    /** The card of sources: the editor puts it under its tabs. */
    val sourcesView: View get() = chipScroll

    var sourcesVisible: Boolean
        get() = chipScroll.visibility == VISIBLE
        set(value) {
            chipScroll.visibility = if (value) VISIBLE else GONE
        }

    /** A picture picked in the file browser: it becomes the card after the current wallpaper. */
    fun onBrowsed(uri: Uri) {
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

    /** Makes the previews again, with what was applied meanwhile (a clock, shortcuts, Cocoon). */
    fun rerenderPreviews(after: Long = 0L) {
        postDelayed(
            {
                for (i in 0 until cards.childCount) {
                    (cards.getChildViewHolder(cards.getChildAt(i)) as? CardHolder)?.let {
                        it.refreshPreview()
                    }
                }
            },
            after,
        )
    }

    /** Sets the wallpaper of the card in the middle for this screen; [onDone] says if it worked. */
    /** Back to the wallpaper in use (the edit was discarded). */
    fun resetToCurrent() {
        pendingWall = walls.firstOrNull()
        appliedWall = null
        cards.scrollToPosition(0)
        cards.post { arrange() }
    }

    /** A wallpaper other than the one in use is in the middle: there is something to apply. */
    fun hasChange(): Boolean {
        val wall = pendingWall ?: return false
        return wall.source != SOURCE_CURRENT && wall !== appliedWall
    }

    fun applyWallpaper(onDone: (Boolean) -> Unit) {
        val wall = pendingWall
        if (wall != null && wall.source != SOURCE_CURRENT) appliedWall = wall
        if (wall == null || wall.source == SOURCE_CURRENT) {
            onDone(true)
            return
        }
        val flag = if (isLock) WallpaperManager.FLAG_LOCK else WallpaperManager.FLAG_SYSTEM
        io.execute {
            var ok = true
            val bitmap = fullBitmap(wall)
            if (bitmap == null) {
                ok = false
            } else {
                try {
                    WallpaperManager.getInstance(context).setBitmap(bitmap, null, true, flag)
                } catch (e: Exception) {
                    ok = false
                }
            }
            post { onDone(ok) }
        }
    }

    /** Stops the loading threads. */
    fun release() {
        LockPreviewState.removeListener(follow)
        io.shutdownNow()
    }

    companion object {
        private const val RESIZE_SETTLE_MS = 350L
        private const val FIXED_CARD_HEIGHT = 0.38f
        private const val GRAPHIUM_PACKAGE = "com.graphium.wallpapers"
        private const val SOURCE_ALL = 0
        private const val SOURCE_GRAPHIUM = 1
        private const val SOURCE_DEVICE = 2
        private const val SOURCE_CURRENT = 3
        private const val SOURCE_BROWSE = 4
        private const val MAX_DEVICE = 60
        private const val CARD_WIDTH = 0.62f
        private const val CARD_MARGIN = 16
        private const val CARD_HEIGHT = 0.98f
        private const val SIDE_SHRINK = 0.2f
        private const val LIVE_DISTANCE = 2.2f
        private const val CORNER_RADIUS = 25
    }
}
