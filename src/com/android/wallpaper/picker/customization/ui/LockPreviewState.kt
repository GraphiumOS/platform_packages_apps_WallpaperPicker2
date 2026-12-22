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

import android.graphics.drawable.Drawable
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * What the drawn lock screen on each wallpaper card shows besides the wallpaper: the picture of the
 * clock picked, and the two shortcuts picked. The editor's panels (in ThemePicker) put them here as
 * they are picked, and the cards follow.
 */
object LockPreviewState {
    var clock: Drawable? = null
        private set
    var leftShortcut: Drawable? = null
        private set
    var rightShortcut: Drawable? = null
        private set

    /** The picked clock's colour (null: the wallpaper's), and whether it is the large one. */
    var clockColor: Int? = null
        private set
    var clockLarge: Boolean = true
        private set

    /** A wallpaper other than the one in use has been slid to: there is something to apply. */
    val wallpaperChanged = MutableStateFlow(false)

    private val listeners = ArrayList<Runnable>()

    /** The home screen: columns and rows of the grid, and how round the icons are (0 to 0.5). */
    var gridColumns: Int = 4
        private set
    var gridRows: Int = 5
        private set
    var iconRoundness: Float = 0.5f
        private set

    fun setGrid(columns: Int, rows: Int) {
        gridColumns = columns.coerceIn(3, 7)
        gridRows = rows.coerceIn(3, 8)
        changed()
    }

    fun setIconRoundness(value: Float) {
        iconRoundness = value
        changed()
    }

    fun setClockLook(color: Int?, large: Boolean) {
        clockColor = color
        clockLarge = large
        changed()
    }

    fun setClock(drawable: Drawable?) {
        clock = drawable
        changed()
    }

    fun setShortcuts(left: Drawable?, right: Drawable?) {
        leftShortcut = left
        rightShortcut = right
        changed()
    }

    fun addListener(listener: Runnable) {
        if (!listeners.contains(listener)) listeners.add(listener)
    }

    fun removeListener(listener: Runnable) {
        listeners.remove(listener)
    }

    private fun changed() {
        ArrayList(listeners).forEach { it.run() }
    }
}
