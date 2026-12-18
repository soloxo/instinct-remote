package com.instinct.remote

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private fun Context.dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

// -----------------------------------------------------------------------------
// 1. Chat Bubble Adapter (operator right-aligned, user left-aligned)
// -----------------------------------------------------------------------------
class ChatAdapter : RecyclerView.Adapter<ChatAdapter.VH>() {
    private var items: List<ChatMessage> = emptyList()
    private val fmt = SimpleDateFormat("HH:mm", Locale.US)

    fun submit(list: List<ChatMessage>) {
        items = list
        notifyDataSetChanged()
    }

    class VH(val row: LinearLayout, val bubble: LinearLayout, val tvText: TextView, val tvTime: TextView) :
        RecyclerView.ViewHolder(row)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val ctx = parent.context
        val row = LinearLayout(ctx).apply {
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            orientation = LinearLayout.HORIZONTAL
            setPadding(ctx.dp(4), ctx.dp(4), ctx.dp(4), ctx.dp(4))
        }
        val bubble = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            val p = ctx.dp(12)
            setPadding(p, ctx.dp(8), p, ctx.dp(8))
        }
        val tvText = TextView(ctx).apply {
            textSize = 14f
        }
        val tvTime = TextView(ctx).apply {
            textSize = 10f
            setPadding(0, ctx.dp(4), 0, 0)
        }
        bubble.addView(tvText)
        bubble.addView(tvTime)
        row.addView(bubble)
        return VH(row, bubble, tvText, tvTime)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val ctx = holder.row.context
        val msg = items[position]
        val isOperator = msg.role == "operator"

        // Operator right-aligned, user ("me") left-aligned
        holder.row.gravity = if (isOperator) Gravity.END else Gravity.START
        val bgColor = ContextCompat.getColor(ctx, if (isOperator) R.color.bubble_operator else R.color.bubble_me)
        holder.bubble.background = GradientDrawable().apply {
            setColor(bgColor)
            cornerRadius = ctx.dp(16).toFloat()
        }
        holder.tvText.text = msg.text
        holder.tvText.setTextColor(
            if (isOperator) Color.WHITE else ContextCompat.getColor(ctx, R.color.text_primary)
        )
        holder.tvTime.text = "${if (isOperator) "Operator" else "Me"} • ${fmt.format(Date(msg.ts))}"
        holder.tvTime.setTextColor(
            if (isOperator) Color.parseColor("#E0F2F1") else ContextCompat.getColor(ctx, R.color.text_secondary)
        )
    }

    override fun getItemCount(): Int = items.size
}

// -----------------------------------------------------------------------------
// 2. Macros List Adapter
// -----------------------------------------------------------------------------
data class MacroItem(
    val name: String,
    val description: String,
    val stepCount: Int,
    val needsAdjustment: Boolean
)

class MacroAdapter(
    private val onRun: (MacroItem) -> Unit,
    private val onLongPress: (MacroItem) -> Unit
) : RecyclerView.Adapter<MacroAdapter.VH>() {

    private var items: List<MacroItem> = emptyList()

    fun submit(list: List<MacroItem>) {
        items = list
        notifyDataSetChanged()
    }

    class VH(val card: MaterialCardView, val tvTitle: TextView, val tvDesc: TextView, val btnRun: MaterialButton) :
        RecyclerView.ViewHolder(card)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val ctx = parent.context
        val card = MaterialCardView(ctx).apply {
            layoutParams = ViewGroup.MarginLayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = ctx.dp(8) }
            radius = ctx.dp(16).toFloat()
            setCardBackgroundColor(ContextCompat.getColor(ctx, R.color.bg_card))
            strokeWidth = 0
        }
        val inner = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ctx.dp(14), ctx.dp(12), ctx.dp(14), ctx.dp(12))
        }
        val textCol = LinearLayout(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            orientation = LinearLayout.VERTICAL
        }
        val tvTitle = TextView(ctx).apply {
            textSize = 15f
            setTextColor(ContextCompat.getColor(ctx, R.color.text_primary))
        }
        val tvDesc = TextView(ctx).apply {
            textSize = 12f
            setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))
        }
        textCol.addView(tvTitle)
        textCol.addView(tvDesc)

        val btnRun = MaterialButton(ctx).apply {
            text = ctx.getString(R.string.run)
            isAllCaps = false
            cornerRadius = ctx.dp(12)
        }

        inner.addView(textCol)
        inner.addView(btnRun)
        card.addView(inner)
        return VH(card, tvTitle, tvDesc, btnRun)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        val badge = if (item.needsAdjustment) " • Template" else ""
        holder.tvTitle.text = "${item.name} (${item.stepCount} steps$badge)"
        holder.tvDesc.text = item.description.ifBlank { "Long press for Rename / Duplicate / Delete / JSON" }
        holder.btnRun.setOnClickListener { onRun(item) }
        holder.card.setOnLongClickListener {
            onLongPress(item)
            true
        }
    }

    override fun getItemCount(): Int = items.size
}

// -----------------------------------------------------------------------------
// 3. Command Log Adapter
// -----------------------------------------------------------------------------
class CommandLogAdapter(
    private val onClick: (CommandLogEntry) -> Unit
) : RecyclerView.Adapter<CommandLogAdapter.VH>() {

    private var items: List<CommandLogEntry> = emptyList()

    fun submit(list: List<CommandLogEntry>) {
        items = list
        notifyDataSetChanged()
    }

    class VH(val card: MaterialCardView, val tvHead: TextView, val tvSub: TextView) :
        RecyclerView.ViewHolder(card)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val ctx = parent.context
        val card = MaterialCardView(ctx).apply {
            layoutParams = ViewGroup.MarginLayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = ctx.dp(6) }
            radius = ctx.dp(12).toFloat()
            setCardBackgroundColor(ContextCompat.getColor(ctx, R.color.bg_card))
            strokeWidth = 0
        }
        val inner = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(12), ctx.dp(10), ctx.dp(12), ctx.dp(10))
        }
        val tvHead = TextView(ctx).apply {
            textSize = 13f
            typeface = android.graphics.Typeface.MONOSPACE
        }
        val tvSub = TextView(ctx).apply {
            textSize = 12f
            setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))
        }
        inner.addView(tvHead)
        inner.addView(tvSub)
        card.addView(inner)
        return VH(card, tvHead, tvSub)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val ctx = holder.card.context
        val item = items[position]
        val statusStr = if (item.ok) "OK" else "FAIL"
        holder.tvHead.text = "${item.timeStr}  [$statusStr]  ${item.op}  (${item.durationMs}ms)"
        holder.tvHead.setTextColor(
            ContextCompat.getColor(ctx, if (item.ok) R.color.status_ok else R.color.status_err)
        )
        holder.tvSub.text = item.summary
        holder.card.setOnClickListener { onClick(item) }
    }

    override fun getItemCount(): Int = items.size
}

// -----------------------------------------------------------------------------
// 4. Recent Notifications Adapter (tap to open app)
// -----------------------------------------------------------------------------
class NotificationListAdapter(
    private val onOpenApp: (String) -> Unit
) : RecyclerView.Adapter<NotificationListAdapter.VH>() {

    private var items: List<RemoteNotificationListener.NotifEntry> = emptyList()
    private val fmt = SimpleDateFormat("HH:mm", Locale.US)

    fun submit(list: List<RemoteNotificationListener.NotifEntry>) {
        items = list
        notifyDataSetChanged()
    }

    class VH(val row: LinearLayout, val tvTop: TextView, val tvBody: TextView) : RecyclerView.ViewHolder(row)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val ctx = parent.context
        val row = LinearLayout(ctx).apply {
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(4), ctx.dp(6), ctx.dp(4), ctx.dp(6))
        }
        val tvTop = TextView(ctx).apply {
            textSize = 13f
            setTextColor(ContextCompat.getColor(ctx, R.color.text_primary))
        }
        val tvBody = TextView(ctx).apply {
            textSize = 12f
            setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))
        }
        row.addView(tvTop)
        row.addView(tvBody)
        return VH(row, tvTop, tvBody)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val entry = items[position]
        holder.tvTop.text = "${entry.appLabel} • ${entry.title} (${fmt.format(Date(entry.postTime))})"
        holder.tvBody.text = entry.text
        holder.row.setOnClickListener { onOpenApp(entry.packageName) }
    }

    override fun getItemCount(): Int = items.size
}

// -----------------------------------------------------------------------------
// 5. Approval Inbox Adapter
// -----------------------------------------------------------------------------
class ApprovalInboxAdapter(
    private val onResolve: (token: String, approved: Boolean) -> Unit
) : RecyclerView.Adapter<ApprovalInboxAdapter.VH>() {

    private var items: List<ApprovalGate.PendingRequest> = emptyList()

    fun submit(list: List<ApprovalGate.PendingRequest>) {
        items = list
        notifyDataSetChanged()
    }

    class VH(
        val row: LinearLayout,
        val tvSummary: TextView,
        val btnApprove: MaterialButton,
        val btnDeny: MaterialButton
    ) : RecyclerView.ViewHolder(row)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val ctx = parent.context
        val row = LinearLayout(ctx).apply {
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(4), ctx.dp(6), ctx.dp(4), ctx.dp(6))
        }
        val tvSummary = TextView(ctx).apply {
            textSize = 13f
            setTextColor(ContextCompat.getColor(ctx, R.color.text_primary))
        }
        val btns = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, ctx.dp(6), 0, 0)
        }
        val btnDeny = MaterialButton(ctx).apply {
            text = ctx.getString(R.string.deny)
            isAllCaps = false
            setBackgroundColor(ContextCompat.getColor(ctx, R.color.status_err))
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = ctx.dp(6)
            }
        }
        val btnApprove = MaterialButton(ctx).apply {
            text = ctx.getString(R.string.approve)
            isAllCaps = false
            setBackgroundColor(ContextCompat.getColor(ctx, R.color.status_ok))
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        btns.addView(btnDeny)
        btns.addView(btnApprove)
        row.addView(tvSummary)
        row.addView(btns)
        return VH(row, tvSummary, btnApprove, btnDeny)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val req = items[position]
        val secsLeft = ((req.deadlineMs - System.currentTimeMillis()) / 1000L).coerceAtLeast(0L)
        holder.tvSummary.text = "${req.summary} (${secsLeft}s)"
        holder.btnApprove.setOnClickListener { onResolve(req.localToken, true) }
        holder.btnDeny.setOnClickListener { onResolve(req.localToken, false) }
    }

    override fun getItemCount(): Int = items.size
}
