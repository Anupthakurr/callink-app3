package com.callmind.ai.ui

import android.content.Context
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import com.callmind.ai.R
import com.callmind.ai.backend.TranscriptLine

object TranscriptRenderer {
    fun render(
        context: Context,
        container: LinearLayout,
        lines: List<TranscriptLine>,
        emptyLabel: String,
        darkSurface: Boolean = false,
    ) {
        container.removeAllViews()
        if (lines.isEmpty()) {
            if (emptyLabel.isNotEmpty()) {
                container.addView(
                    TextView(context).apply {
                        text = emptyLabel
                        setTextColor(context.getColor(if (darkSurface) R.color.incall_muted else R.color.muted))
                        textSize = 13f
                        gravity = Gravity.CENTER
                        setPadding(0, dp(context, 12), 0, dp(context, 12))
                    },
                )
            }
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
                    topMargin = dp(context, 8)
                }
            }
            val roleLabel = TextView(context).apply {
                text = if (isAgent) "CallMind AI" else "Caller"
                textSize = 10f
                setTextColor(context.getColor(if (darkSurface) R.color.incall_muted else R.color.muted))
                setPadding(dp(context, 6), 0, dp(context, 6), dp(context, 3))
            }
            val bubble = TextView(context).apply {
                text = line.text
                textSize = 14f
                setLineSpacing(0f, 1.2f)
                val bgRes = when {
                    darkSurface && isAgent -> R.drawable.bg_bubble_incall_agent
                    darkSurface -> R.drawable.bg_bubble_incall_caller
                    isAgent -> R.drawable.bg_bubble_agent
                    else -> R.drawable.bg_bubble_caller
                }
                val textColor = when {
                    isAgent -> R.color.bubble_agent_text
                    darkSurface -> R.color.incall_ink
                    else -> R.color.ink
                }
                setBackgroundResource(bgRes)
                setTextColor(context.getColor(textColor))
                setPadding(dp(context, 14), dp(context, 10), dp(context, 14), dp(context, 10))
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
