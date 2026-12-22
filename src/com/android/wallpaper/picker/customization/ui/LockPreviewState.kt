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

    private val listeners = ArrayList<Runnable>()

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
