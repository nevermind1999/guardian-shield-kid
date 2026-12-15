package com.guardianshield.child.widget

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.AttributeSet
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.TextView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.guardianshield.child.HomeGridAdapter
import com.guardianshield.child.R
import com.guardianshield.child.model.AppEntry
import com.guardianshield.child.util.GuardianPrefs
import com.guardianshield.child.util.Ui
import com.guardianshield.child.util.Ui.margins
import java.text.Collator
import java.text.Normalizer
import java.util.Locale

/**
 * Todos os apps, em ordem alfabética, com busca e barra de letras. Vive dentro da própria
 * tela inicial (só alterna a visibilidade), por isso abre na hora e já vem desenhada.
 */
class AppDrawerView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : FrameLayout(context, attrs) {

    var onLaunch: (AppEntry, View) -> Unit = { _, _ -> }
    var onLongPress: (AppEntry, View) -> Unit = { _, _ -> }

    private var apps: List<AppEntry> = emptyList()
    private val rows = mutableListOf<Any>() // String = letra, AppEntry = app
    private val adapter = Adapter()
    private val manager = GridLayoutManager(context, 4)
    private val list = RecyclerView(context)
    private val search = EditText(context)
    private val letters = LetterBar(context)
    private val bubble = TextView(context)
    private val empty = Ui.text(context, "Nenhum app com esse nome.", 14f, Ui.col(Ui.MUTED), center = true)

    val isOpen get() = visibility == View.VISIBLE

    init {
        setBackgroundColor(Ui.col("#0F1020"))
        isClickable = true
        visibility = View.GONE

        val column = Ui.column(context)
        search.apply {
            hint = "Buscar app"
            inputType = InputType.TYPE_CLASS_TEXT
            isSingleLine = true
            textSize = 15f
            setTextColor(-1)
            setHintTextColor(Ui.col("#C8C6D0"))
            background = Ui.shape(context, 0x17FFFFFF, 22)
            setCompoundDrawablesWithIntrinsicBounds(R.drawable.gp_search, 0, 0, 0)
            compoundDrawablePadding = Ui.dp(context, 10)
            setPadding(Ui.dp(context, 16), 0, Ui.dp(context, 16), 0)
            layoutParams = Ui.lp(h = Ui.dp(context, 46))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) = rebuild()
            })
        }
        column.addView(search.margins(context, 14, 8, 14, 4))
        column.addView(empty.margins(context, top = 30))

        manager.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int) = if (rows[position] is String) manager.spanCount else 1
        }
        list.layoutManager = manager
        list.adapter = adapter
        list.clipToPadding = false
        list.itemAnimator = null
        list.setItemViewCacheSize(24)
        list.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(view: RecyclerView, dx: Int, dy: Int) = markVisibleLetter()
        })
        val body = FrameLayout(context).apply { layoutParams = Ui.lp(h = 0, weight = 1f) }
        body.addView(list, LayoutParams(Ui.MATCH, Ui.MATCH))
        body.addView(letters, LayoutParams(Ui.dp(context, 30), Ui.MATCH, Gravity.END))
        bubble.apply {
            gravity = Gravity.CENTER
            textSize = 26f
            setTextColor(-1)
            typeface = Typeface.DEFAULT_BOLD
            visibility = View.GONE
        }
        body.addView(bubble, LayoutParams(Ui.dp(context, 62), Ui.dp(context, 62), Gravity.END or Gravity.TOP).apply {
            rightMargin = Ui.dp(context, 40)
        })
        column.addView(body)
        addView(column)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        // Folga no fim pra última letra também conseguir subir até o topo.
        list.setPadding(Ui.dp(context, 8), 0, Ui.dp(context, 30), (h * 0.6f).toInt())
    }

    fun setApps(newApps: List<AppEntry>) {
        val collator = Collator.getInstance(Locale("pt", "BR"))
        apps = newApps.sortedWith { a, b -> collator.compare(a.label, b.label) }
        rebuild()
    }

    fun open() {
        if (isOpen) return
        if (search.text.isNotEmpty()) search.setText("")
        list.scrollToPosition(0)
        manager.spanCount = maxOf(4, GuardianPrefs.homeGridColumns(context))
        bubble.background = Ui.shape(context, Ui.accent(context), 31)
        rebuild()
        visibility = View.VISIBLE
    }

    fun close() {
        if (!isOpen) return
        (context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(windowToken, 0)
        search.clearFocus()
        visibility = View.GONE
    }

    /** Redesenha mantendo a posição (ex.: a lista de bloqueio dos pais mudou). */
    fun refresh() = adapter.notifyDataSetChanged()

    private fun letterOf(label: String): String {
        val first = Normalizer.normalize(label.trim(), Normalizer.Form.NFD).firstOrNull()?.uppercaseChar() ?: '#'
        return if (first in 'A'..'Z') first.toString() else "#"
    }

    private fun rebuild() {
        val query = search.text.toString().trim()
        val shown = if (query.isEmpty()) apps else apps.filter { it.label.contains(query, ignoreCase = true) }
        rows.clear()
        // Nomes que começam com número/símbolo vão juntos, no topo.
        shown.groupBy { letterOf(it.label) }.toSortedMap().forEach { (letter, group) ->
            rows.add(letter)
            rows.addAll(group)
        }
        empty.visibility = if (shown.isEmpty()) View.VISIBLE else View.GONE
        letters.present = rows.filterIsInstance<String>().toSet()
        adapter.notifyDataSetChanged()
        list.post { markVisibleLetter() }
    }

    private fun markVisibleLetter() {
        val position = manager.findFirstVisibleItemPosition()
        if (position < 0 || position >= rows.size) return
        for (i in position downTo 0) {
            val row = rows[i]
            if (row is String) {
                letters.current = row
                return
            }
        }
    }

    private fun jumpTo(letter: String, y: Float) {
        val index = rows.indexOfFirst { it is String && it >= letter }.takeIf { it >= 0 }
            ?: rows.indexOfLast { it is String }
        if (index < 0) return
        manager.scrollToPositionWithOffset(index, 0)
        val found = rows[index] as String
        letters.current = found
        bubble.text = found
        bubble.translationY = (y - Ui.dp(context, 31)).coerceIn(0f, maxOf(0f, (letters.height - Ui.dp(context, 62)).toFloat()))
        bubble.visibility = View.VISIBLE
    }

    /** Barra de letras: toque ou arraste pra pular. As sem nenhum app ficam apagadas. */
    private inner class LetterBar(context: Context) : View(context) {
        private val all = ('A'..'Z').map { it.toString() }
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
        var present: Set<String> = emptySet()
            set(value) { field = value; invalidate() }
        var current: String = ""
            set(value) { if (field != value) { field = value; invalidate() } }

        private fun step() = minOf(height / 26f, Ui.dp(context, 22).toFloat())
        private fun start() = (height - step() * 26) / 2

        override fun onDraw(canvas: Canvas) {
            val step = step()
            paint.textSize = step * 0.62f
            all.forEachIndexed { i, letter ->
                val cy = start() + step * i + step / 2
                if (letter == current) {
                    paint.color = Ui.accent(context)
                    canvas.drawCircle(width / 2f, cy, step * 0.55f, paint)
                }
                paint.color = -1
                paint.alpha = if (letter == current) 255 else if (letter in present) 220 else 70
                paint.typeface = Typeface.DEFAULT_BOLD
                canvas.drawText(letter, width / 2f, cy - (paint.ascent() + paint.descent()) / 2, paint)
            }
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                    parent.requestDisallowInterceptTouchEvent(true)
                    jumpTo(all[((event.y - start()) / step()).toInt().coerceIn(0, 25)], event.y)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> bubble.visibility = View.GONE
            }
            return true
        }
    }

    private inner class Adapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount() = rows.size
        override fun getItemViewType(position: Int) = if (rows[position] is String) 0 else 1

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder =
            if (viewType == 0) {
                val header = Ui.text(context, "", 14f, bold = true).apply {
                    layoutParams = RecyclerView.LayoutParams(Ui.MATCH, Ui.WRAP)
                    setPadding(Ui.dp(context, 12), Ui.dp(context, 14), 0, Ui.dp(context, 6))
                }
                object : RecyclerView.ViewHolder(header) {}
            } else {
                HomeGridAdapter.AppViewHolder(LayoutInflater.from(context).inflate(R.layout.item_app_icon, parent, false))
            }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val row = rows[position]
            if (row is String) {
                (holder.itemView as TextView).apply {
                    text = row
                    setTextColor(Ui.accent(context))
                }
                return
            }
            val app = row as AppEntry
            val always = app.packageName in GuardianPrefs.alwaysAvailablePackages(context)
            val blocked = !always && app.packageName != context.packageName && (GuardianPrefs.allAppsLocked(context) || app.packageName in GuardianPrefs.blockedPackages(context))
            (holder as HomeGridAdapter.AppViewHolder).bind(app, blocked, always, false, onLaunch) { entry, source ->
                onLongPress(entry, source.itemView)
            }
        }
    }
}
