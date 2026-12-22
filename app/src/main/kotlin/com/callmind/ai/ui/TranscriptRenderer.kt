package com.callmind.ai.ui

import android.content.Context
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import com.callmind.ai.R
import com.callmind.ai.backend.TranscriptLine

object TranscriptRenderer {
    fun render(context: Context, container: LinearLayout, lines: List<TranscriptLine>, emptyLabel: String) {
        container.removeAllViews()
        if (lines.isEmpty()) {
            container.addView(
                TextView(context).apply {
                    text = emptyLabel
                    setTextColor(context.getColor(R.color.muted))
                    textSize = 13f
                    setPadding(0, dp(context, 8), 0, dp(context, 8))
                },
            )
            return
        }
        for (line in lines) {
            val isAgent = line.role == "agent"
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = if (isAgent) Gravity.END else Gravity.START
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    topMargin = dp(context, 6)
                }
            }
            val roleLabel = TextView(context).apply {
                text = if (isAgent) "AI" else "Caller"
                textSize = 11f
                setTextColor(context.getColor(R.color.muted))
                setPadding(dp(context, 4), 0, dp(context, 4), dp(context, 2))
            }
            val bubble = TextView(context).apply {
                text = line.text
                textSize = 14f
                setBackgroundResource(if (isAgent) R.drawable.bg_bubble_agent else R.drawable.bg_bubble_caller)
                setTextColor(context.getColor(if (isAgent) R.color.bubble_agent_text else R.color.ink))
                setPadding(dp(context, 12), dp(context, 8), dp(context, 12), dp(context, 8))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    if (isAgent) marginStart = dp(context, 48) else marginEnd = dp(context, 48)
                }
            }
            row.addView(roleLabel)
            row.addView(bubble)
            container.addView(row)
        }
    }

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()
}
