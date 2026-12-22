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

import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import com.android.wallpaper.R
import com.android.wallpaper.model.Screen
import com.android.wallpaper.picker.customization.ui.viewmodel.CustomizationPickerViewModel2

/**
 * The first page of Wallpaper & style: Lock screen or Home screen. What is picked is the screen
 * the editor opens on.
 */
class ScreenSplitFragment : Fragment() {

    private val viewModel: CustomizationPickerViewModel2 by activityViewModels()

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val context = requireContext()
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(24), dp(24), dp(24))
        }
        fun entry(label: Int, screen: Screen) {
            val value = TypedValue()
            context.theme.resolveAttribute(android.R.attr.textColorPrimary, value, true)
            root.addView(
                TextView(context).apply {
                    setText(label)
                    textSize = 22f
                    gravity = Gravity.CENTER
                    setTextColor(value.data)
                    background =
                        GradientDrawable().apply {
                            cornerRadius = dp(32).toFloat()
                            setColor(Color.argb(40, 128, 128, 128))
                        }
                    setOnClickListener {
                        viewModel.selectPreviewScreen(screen)
                        startActivity(
                            Intent(requireContext(), ScreenStyleActivity::class.java)
                                .putExtra(
                                    ScreenStyleActivity.EXTRA_SCREEN,
                                    if (screen == Screen.LOCK_SCREEN) ScreenStyleActivity.SCREEN_LOCK
                                    else ScreenStyleActivity.SCREEN_HOME,
                                )
                        )
                    }
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(160)).apply {
                    setMargins(0, dp(12), 0, dp(12))
                },
            )
        }
        entry(R.string.lock_screen_tab, Screen.LOCK_SCREEN)
        entry(R.string.home_screen_tab, Screen.HOME_SCREEN)
        return root
    }
}
