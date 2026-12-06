package com.uoai.provider.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ShowChart
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.AlignmentLine
import androidx.compose.ui.layout.HorizontalAlignmentLine
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.BaselineShift
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

/** Parsed AST nodes for pure-Kotlin LaTeX mathematical layout and inline formatting. */
internal sealed interface MathNode {
    data class Row(val children: List<MathNode>) : MathNode
    data class Text(val value: String, val italic: Boolean = false, val bold: Boolean = false, val upright: Boolean = false) : MathNode
    data class Fraction(val numerator: MathNode, val denominator: MathNode) : MathNode
    data class Sqrt(val radicand: MathNode, val index: MathNode? = null) : MathNode
    data class Script(val base: MathNode, val sub: MathNode? = null, val sup: MathNode? = null) : MathNode
    data class BigOp(val symbol: String, val lower: MathNode? = null, val upper: MathNode? = null) : MathNode
    data class Accent(val base: MathNode, val kind: String) : MathNode
    data class Delimited(val left: String, val body: MathNode, val right: String) : MathNode
    data class Matrix(val rows: List<List<MathNode>>, val leftDelim: String, val rightDelim: String) : MathNode
}

internal object LatexParser {
    private val SYMBOLS = mapOf(
        "alpha" to "α", "beta" to "β", "gamma" to "γ", "delta" to "δ",
        "epsilon" to "ε", "varepsilon" to "ε", "zeta" to "ζ", "eta" to "η",
        "theta" to "θ", "vartheta" to "ϑ", "iota" to "ι", "kappa" to "κ",
        "lambda" to "λ", "mu" to "μ", "nu" to "ν", "xi" to "ξ",
        "pi" to "π", "varpi" to "ϖ", "rho" to "ρ", "sigma" to "σ",
        "varsigma" to "ς", "tau" to "τ", "upsilon" to "υ", "phi" to "φ",
        "varphi" to "ϕ", "chi" to "χ", "psi" to "ψ", "omega" to "ω",
        "Gamma" to "Γ", "Delta" to "Δ", "Theta" to "Θ", "Lambda" to "Λ",
        "Xi" to "Ξ", "Pi" to "Π", "Sigma" to "Σ", "Upsilon" to "Υ",
        "Phi" to "Φ", "Psi" to "Ψ", "Omega" to "Ω",
        "times" to "×", "cdot" to "·", "div" to "÷", "pm" to "±", "mp" to "∓",
        "ast" to "∗", "star" to "⋆", "circ" to "∘", "bullet" to "•",
        "leq" to "≤", "le" to "≤", "geq" to "≥", "ge" to "≥",
        "neq" to "≠", "ne" to "≠", "approx" to "≈", "equiv" to "≡",
        "sim" to "∼", "simeq" to "≃", "cong" to "≅", "propto" to "∝",
        "ll" to "≪", "gg" to "≫",
        "to" to "→", "rightarrow" to "→", "leftarrow" to "←", "leftrightarrow" to "↔",
        "Rightarrow" to "⇒", "Leftarrow" to "⇐", "Leftrightarrow" to "⇔", "iff" to "⟺",
        "implies" to "⟹", "mapsto" to "↦", "uparrow" to "↑", "downarrow" to "↓",
        "infty" to "∞", "partial" to "∂", "nabla" to "∇", "hbar" to "ℏ", "ell" to "ℓ",
        "forall" to "∀", "exists" to "∃", "nexists" to "∄", "neg" to "¬", "lnot" to "¬",
        "land" to "∧", "wedge" to "∧", "lor" to "∨", "vee" to "∨",
        "in" to "∈", "notin" to "∉", "ni" to "∋",
        "subset" to "⊂", "subseteq" to "⊆", "supset" to "⊃", "supseteq" to "⊇",
        "cup" to "∪", "cap" to "∩", "setminus" to "∖", "emptyset" to "∅", "varnothing" to "∅",
        "angle" to "∠", "degree" to "°", "perp" to "⊥", "parallel" to "∥", "triangle" to "△",
        "dots" to "…", "ldots" to "…", "cdots" to "⋯", "vdots" to "⋮", "ddots" to "⋱",
        "therefore" to "∴", "because" to "∵", "prime" to "′",
        "langle" to "⟨", "rangle" to "⟩", "lfloor" to "⌊", "rfloor" to "⌋",
        "lceil" to "⌈", "rceil" to "⌉", "mid" to "|", "Vert" to "‖",
        "quad" to "  ", "qquad" to "    ", "," to " ", ";" to " ", ":" to " ", "!" to "",
        "%" to "%", "&" to "&", "$" to "$", "#" to "#", "_" to "_", "{" to "{", "}" to "}",
    )

    private val BLACKBOARD = mapOf(
        "R" to "ℝ", "N" to "ℕ", "Z" to "ℤ", "Q" to "ℚ", "C" to "ℂ", "F" to "𝔽", "E" to "𝔼", "P" to "ℙ",
    )

    private val BIG_OPS = mapOf(
        "sum" to "∑", "prod" to "∏", "coprod" to "∐",
        "int" to "∫", "iint" to "∬", "iiint" to "∭", "oint" to "∮",
        "bigcup" to "⋃", "bigcap" to "⋂", "bigvee" to "⋁", "bigwedge" to "⋀",
        "lim" to "lim", "limsup" to "lim sup", "liminf" to "lim inf",
        "max" to "max", "min" to "min", "sup" to "sup", "inf" to "inf", "arg" to "arg",
    )

    private val UPRIGHT_FUNCS = setOf(
        "sin", "cos", "tan", "cot", "sec", "csc", "arcsin", "arccos", "arctan",
        "sinh", "cosh", "tanh", "log", "ln", "exp", "det", "dim", "gcd", "lcm",
        "mod", "bmod", "pmod", "Pr", "deg", "ker", "rank", "tr", "argmin", "argmax",
    )

    fun parse(rawLatex: String): MathNode {
        val state = ParseState(rawLatex.trim())
        val node = state.parseSequence(stopAtBrace = false)
        return simplify(node)
    }

    /** Formats inline LaTeX (like `x^2 + \frac{a}{b}`) into styled Compose [AnnotatedString]. */
    fun formatInline(rawLatex: String, baseSizeSp: Float = 14f): AnnotatedString {
        val ast = parse(rawLatex)
        return buildAnnotatedString {
            appendNodeInline(ast, baseSizeSp)
        }
    }

    private fun AnnotatedString.Builder.appendNodeInline(node: MathNode, baseSizeSp: Float) {
        when (node) {
            is MathNode.Row -> node.children.forEach { appendNodeInline(it, baseSizeSp) }
            is MathNode.Text -> {
                val style = SpanStyle(
                    fontFamily = if (node.upright) FontFamily.SansSerif else FontFamily.Serif,
                    fontStyle = if (node.italic && !node.upright) FontStyle.Italic else FontStyle.Normal,
                    fontWeight = if (node.bold) FontWeight.Bold else FontWeight.Normal,
                )
                pushStyle(style)
                append(node.value)
                pop()
            }
            is MathNode.Fraction -> {
                append("(")
                appendNodeInline(node.numerator, baseSizeSp)
                append(")/(")
                appendNodeInline(node.denominator, baseSizeSp)
                append(")")
            }
            is MathNode.Sqrt -> {
                if (node.index != null) {
                    pushStyle(SpanStyle(baselineShift = BaselineShift.Superscript, fontSize = (baseSizeSp * 0.72f).sp))
                    appendNodeInline(node.index, baseSizeSp * 0.72f)
                    pop()
                }
                append("√(")
                appendNodeInline(node.radicand, baseSizeSp)
                append(")")
            }
            is MathNode.Script -> {
                appendNodeInline(node.base, baseSizeSp)
                node.sub?.let {
                    pushStyle(SpanStyle(baselineShift = BaselineShift.Subscript, fontSize = (baseSizeSp * 0.74f).sp))
                    appendNodeInline(it, baseSizeSp * 0.74f)
                    pop()
                }
                node.sup?.let {
                    pushStyle(SpanStyle(baselineShift = BaselineShift.Superscript, fontSize = (baseSizeSp * 0.74f).sp))
                    appendNodeInline(it, baseSizeSp * 0.74f)
                    pop()
                }
            }
            is MathNode.BigOp -> {
                pushStyle(SpanStyle(fontFamily = FontFamily.Serif, fontWeight = FontWeight.Medium))
                append(node.symbol)
                pop()
                node.lower?.let {
                    pushStyle(SpanStyle(baselineShift = BaselineShift.Subscript, fontSize = (baseSizeSp * 0.72f).sp))
                    appendNodeInline(it, baseSizeSp * 0.72f)
                    pop()
                }
                node.upper?.let {
                    pushStyle(SpanStyle(baselineShift = BaselineShift.Superscript, fontSize = (baseSizeSp * 0.72f).sp))
                    appendNodeInline(it, baseSizeSp * 0.72f)
                    pop()
                }
            }
            is MathNode.Accent -> {
                appendNodeInline(node.base, baseSizeSp)
                when (node.kind) {
                    "vec" -> append("\u20D7")
                    "hat" -> append("\u0302")
                    "bar", "overline" -> append("\u0304")
                    "dot" -> append("\u0307")
                }
            }
            is MathNode.Delimited -> {
                if (node.left.isNotEmpty()) append(node.left)
                appendNodeInline(node.body, baseSizeSp)
                if (node.right.isNotEmpty()) append(node.right)
            }
            is MathNode.Matrix -> {
                append(node.leftDelim)
                node.rows.forEachIndexed { rIdx, row ->
                    if (rIdx > 0) append("; ")
                    row.forEachIndexed { cIdx, cell ->
                        if (cIdx > 0) append(", ")
                        appendNodeInline(cell, baseSizeSp)
                    }
                }
                append(node.rightDelim)
            }
        }
    }

    private fun simplify(node: MathNode): MathNode = when (node) {
        is MathNode.Row -> {
            val cleaned = node.children.map(::simplify).filter { it !is MathNode.Row || it.children.isNotEmpty() }
            if (cleaned.size == 1) cleaned.first() else MathNode.Row(cleaned)
        }
        else -> node
    }

    private class ParseState(private val s: String) {
        private var pos = 0

        fun parseSequence(stopAtBrace: Boolean, stopAtEndEnv: Boolean = false, stopAtDelim: Boolean = false): MathNode {
            val items = mutableListOf<MathNode>()
            while (pos < s.length) {
                if (stopAtBrace && s[pos] == '}') {
                    pos++
                    break
                }
                if (stopAtEndEnv && (s.startsWith("\\end{", pos) || s[pos] == '&' || s.startsWith("\\\\", pos))) {
                    break
                }
                if (stopAtDelim && s.startsWith("\\right", pos)) {
                    break
                }
                val ch = s[pos]
                if (ch.isWhitespace()) {
                    pos++
                    // Preserve single space around text/relations if appropriate, skip redundant spaces
                    continue
                }
                val atom = parseAtom() ?: break
                val scripted = parseScripts(atom)
                items += scripted
            }
            return MathNode.Row(items)
        }

        private fun parseAtom(): MathNode? {
            skipSpaces()
            if (pos >= s.length) return null
            val ch = s[pos]
            return when {
                ch == '{' -> {
                    pos++
                    parseSequence(stopAtBrace = true)
                }
                ch == '\\' -> parseCommand()
                ch in charArrayOf('+', '-', '=', '<', '>', ',', ';', ':', '(', ')', '[', ']', '|', '/', '!') -> {
                    pos++
                    val display = when (ch) {
                        '-' -> " − "
                        '+' -> " + "
                        '=' -> " = "
                        '<' -> " < "
                        '>' -> " > "
                        ',' -> ", "
                        else -> ch.toString()
                    }
                    MathNode.Text(display, upright = true)
                }
                ch.isDigit() || ch == '.' -> {
                    val start = pos
                    while (pos < s.length && (s[pos].isDigit() || s[pos] == '.')) pos++
                    MathNode.Text(s.substring(start, pos), italic = false)
                }
                ch.isLetter() -> {
                    pos++
                    MathNode.Text(ch.toString(), italic = true)
                }
                else -> {
                    pos++
                    MathNode.Text(ch.toString())
                }
            }
        }

        private fun parseScripts(base: MathNode): MathNode {
            var sub: MathNode? = null
            var sup: MathNode? = null
            while (true) {
                skipSpaces()
                if (pos >= s.length) break
                val ch = s[pos]
                if (ch == '_' && sub == null) {
                    pos++
                    sub = parseSingleArg()
                } else if (ch == '^' && sup == null) {
                    pos++
                    sup = parseSingleArg()
                } else {
                    break
                }
            }
            if (sub == null && sup == null) return base
            if (base is MathNode.BigOp) {
                return base.copy(lower = sub ?: base.lower, upper = sup ?: base.upper)
            }
            return MathNode.Script(base, sub = sub, sup = sup)
        }

        private fun parseSingleArg(): MathNode {
            skipSpaces()
            if (pos >= s.length) return MathNode.Text("")
            return if (s[pos] == '{') {
                pos++
                parseSequence(stopAtBrace = true)
            } else {
                parseAtom() ?: MathNode.Text("")
            }
        }

        private fun parseBracketOptional(): MathNode? {
            skipSpaces()
            if (pos >= s.length || s[pos] != '[') return null
            pos++
            val end = s.indexOf(']', pos)
            if (end < 0) return null
            val content = s.substring(pos, end)
            pos = end + 1
            return parse(content)
        }

        private fun parseCommand(): MathNode? {
            pos++ // consume '\'
            if (pos >= s.length) return null
            val first = s[pos]
            if (!first.isLetter()) {
                pos++
                if (first == '\\') return MathNode.Text("\n", upright = true)
                val mapped = SYMBOLS[first.toString()] ?: first.toString()
                return MathNode.Text(mapped, upright = true)
            }
            val start = pos
            while (pos < s.length && s[pos].isLetter()) pos++
            val cmd = s.substring(start, pos)

            return when (cmd) {
                "frac", "dfrac", "tfrac" -> {
                    val num = parseSingleArg()
                    val den = parseSingleArg()
                    MathNode.Fraction(num, den)
                }
                "sqrt" -> {
                    val opt = parseBracketOptional()
                    val rad = parseSingleArg()
                    MathNode.Sqrt(radicand = rad, index = opt)
                }
                "left" -> {
                    val leftDelim = parseDelimiterToken()
                    val body = parseSequence(stopAtBrace = false, stopAtDelim = true)
                    val rightDelim = if (s.startsWith("\\right", pos)) {
                        pos += 6
                        parseDelimiterToken()
                    } else {
                        ""
                    }
                    MathNode.Delimited(leftDelim, body, rightDelim)
                }
                "right" -> {
                    pos -= 6 // rewind for parseSequence stopAtDelim
                    null
                }
                "begin" -> parseEnvironment()
                "text", "textrm", "mathrm", "operatorname" -> {
                    val raw = extractBracedRaw()
                    MathNode.Text(raw, upright = true)
                }
                "textbf", "mathbf", "boldsymbol" -> {
                    val raw = extractBracedRaw()
                    MathNode.Text(raw, upright = false, bold = true)
                }
                "mathbb" -> {
                    val raw = extractBracedRaw()
                    val mapped = raw.map { BLACKBOARD[it.toString()] ?: it.toString() }.joinToString("")
                    MathNode.Text(mapped, upright = false, bold = true)
                }
                "vec", "hat", "bar", "overline", "dot" -> {
                    val inner = parseSingleArg()
                    MathNode.Accent(inner, cmd)
                }
                in BIG_OPS -> MathNode.BigOp(BIG_OPS[cmd] ?: cmd)
                in UPRIGHT_FUNCS -> MathNode.Text(" $cmd ", italic = false, upright = true)
                in SYMBOLS -> {
                    val sym = SYMBOLS[cmd]!!
                    val padded = if (cmd in setOf("times", "cdot", "div", "pm", "mp", "leq", "le", "geq", "ge", "neq", "ne", "approx", "equiv", "propto", "to", "rightarrow", "leftarrow", "leftrightarrow", "Rightarrow", "Leftrightarrow", "iff", "implies", "in", "notin", "subset", "subseteq", "cup", "cap")) {
                        " $sym "
                    } else {
                        sym
                    }
                    MathNode.Text(padded, upright = true)
                }
                else -> MathNode.Text(cmd, upright = true)
            }
        }

        private fun parseDelimiterToken(): String {
            skipSpaces()
            if (pos >= s.length) return ""
            if (s[pos] == '.') {
                pos++
                return ""
            }
            if (s[pos] == '\\') {
                pos++
                val start = pos
                if (pos < s.length && !s[pos].isLetter()) {
                    val ch = s[pos++]
                    return ch.toString()
                }
                while (pos < s.length && s[pos].isLetter()) pos++
                val name = s.substring(start, pos)
                return SYMBOLS[name] ?: name
            }
            return s[pos++].toString()
        }

        private fun parseEnvironment(): MathNode {
            val env = extractBracedRaw().trim()
            val rows = mutableListOf<List<MathNode>>()
            var currentRow = mutableListOf<MathNode>()
            while (pos < s.length) {
                skipSpaces()
                if (s.startsWith("\\end{", pos)) {
                    pos += 4
                    extractBracedRaw()
                    break
                }
                val cell = parseSequence(stopAtBrace = false, stopAtEndEnv = true)
                currentRow += cell
                skipSpaces()
                if (pos < s.length && s[pos] == '&') {
                    pos++
                } else if (s.startsWith("\\\\", pos)) {
                    pos += 2
                    rows += currentRow
                    currentRow = mutableListOf()
                }
            }
            if (currentRow.isNotEmpty()) rows += currentRow
            val (ld, rd) = when (env) {
                "pmatrix" -> "(" to ")"
                "bmatrix" -> "[" to "]"
                "vmatrix" -> "|" to "|"
                "Vmatrix" -> "‖" to "‖"
                "Bmatrix", "cases" -> "{" to if (env == "cases") "" else "}"
                else -> "" to ""
            }
            return MathNode.Matrix(rows, ld, rd)
        }

        private fun extractBracedRaw(): String {
            skipSpaces()
            if (pos >= s.length) return ""
            if (s[pos] != '{') return s[pos++].toString()
            pos++
            var depth = 1
            val start = pos
            while (pos < s.length && depth > 0) {
                when (s[pos]) {
                    '{' -> depth++
                    '}' -> depth--
                }
                if (depth > 0) pos++
            }
            val res = s.substring(start, pos)
            if (pos < s.length && s[pos] == '}') pos++
            return res
        }

        private fun skipSpaces() {
            while (pos < s.length && s[pos].isWhitespace()) pos++
        }
    }
}

/** Shared horizontal math axis alignment line so exponents, fractions, and roots keep base operators centered. */
private val MathAxisLine = HorizontalAlignmentLine(merger = { a, b -> minOf(a, b) })

/**
 * Full Compose display mathematics block card (`$$ ... $$` or `\[ ... \]`), rendering true
 * stacked fractions, Canvas square-root radicals, superscripts/subscripts, matrices, and big
 * operator bounds with one-tap Copy LaTeX and inline function plotting when `y = f(x)`.
 */
@Composable
fun MathBlockCard(
    latex: String,
    textColor: Color,
    modifier: Modifier = Modifier,
) {
    val ast = remember(latex) { LatexParser.parse(latex) }
    val plotSpec = remember(latex) { RichVisualParser.fromLatexEquation(latex) }
    val accent = MaterialTheme.colorScheme.primary
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    @Suppress("DEPRECATION")
    val clipboard = LocalClipboardManager.current
    var copied by remember(latex) { mutableStateOf(false) }
    var showPlot by remember(latex) { mutableStateOf(false) }
    val plotProgress by animateFloatAsState(
        targetValue = if (showPlot) 1f else 0f,
        animationSpec = tween(durationMillis = 520, easing = FastOutSlowInEasing),
        label = "inlineMathPlot",
    )

    LaunchedEffect(copied) {
        if (copied) {
            delay(1400L)
            copied = false
        }
    }

    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = modifier.fillMaxWidth().animateContentSize(),
    ) {
        Column {
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 14.dp, vertical = 4.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    MathNodeView(
                        node = ast,
                        fontSize = 16.sp,
                        color = textColor,
                        barColor = textColor.copy(alpha = 0.85f),
                    )
                }
                DisableSelection {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                        modifier = Modifier.padding(end = 6.dp),
                    ) {
                        if (plotSpec != null) {
                            Surface(
                                color = if (showPlot) accent.copy(alpha = 0.14f) else MaterialTheme.colorScheme.surfaceContainerHigh,
                                shape = CircleShape,
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .clickable { showPlot = !showPlot },
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Rounded.ShowChart,
                                        contentDescription = "Plot equation",
                                        tint = accent,
                                        modifier = Modifier.size(13.dp),
                                    )
                                    Text(
                                        text = if (showPlot) "Hide" else "Plot",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = accent,
                                        fontWeight = FontWeight.Medium,
                                    )
                                }
                            }
                        }
                        IconButton(
                            onClick = {
                                clipboard.setText(AnnotatedString(latex.trim()))
                                copied = true
                            },
                            modifier = Modifier.size(28.dp),
                        ) {
                            Icon(
                                imageVector = if (copied) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                                contentDescription = "Copy LaTeX",
                                tint = if (copied) accent else muted,
                                modifier = Modifier.size(15.dp),
                            )
                        }
                    }
                }
            }

            AnimatedVisibility(visible = showPlot && plotSpec != null) {
                if (plotSpec != null) {
                    Column {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        Box(modifier = Modifier.fillMaxWidth().padding(12.dp)) {
                            FunctionPlotCanvas(spec = plotSpec, progress = plotProgress.coerceAtLeast(0.05f))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MathNodeView(
    node: MathNode,
    fontSize: TextUnit,
    color: Color,
    barColor: Color,
) {
    when (node) {
        is MathNode.Row -> {
            Layout(
                content = {
                    node.children.forEach { child ->
                        MathNodeView(child, fontSize, color, barColor)
                    }
                },
            ) { measurables, constraints ->
                val gap = 1.dp.roundToPx()
                val loose = constraints.copy(minWidth = 0)
                val placeables = measurables.map { it.measure(loose) }
                if (placeables.isEmpty()) {
                    layout(0, 0) {}
                } else {
                    val axes = placeables.map { p ->
                        val line = p[MathAxisLine]
                        if (line != AlignmentLine.Unspecified) line else p.height / 2
                    }
                    val maxAxis = axes.maxOrNull() ?: 0
                    val totalW = placeables.sumOf { it.width } + (placeables.size - 1).coerceAtLeast(0) * gap
                    val totalH = placeables.mapIndexed { idx, p -> (maxAxis - axes[idx]) + p.height }.maxOrNull() ?: 0
                    layout(totalW, totalH, alignmentLines = mapOf(MathAxisLine to maxAxis)) {
                        var x = 0
                        placeables.forEachIndexed { idx, p ->
                            p.placeRelative(x, maxAxis - axes[idx])
                            x += p.width + gap
                        }
                    }
                }
            }
        }
        is MathNode.Text -> {
            if (node.value == "\n") {
                Spacer(Modifier.width(4.dp))
            } else {
                Text(
                    text = node.value,
                    fontSize = fontSize,
                    fontFamily = if (node.upright) FontFamily.SansSerif else FontFamily.Serif,
                    fontStyle = if (node.italic && !node.upright) FontStyle.Italic else FontStyle.Normal,
                    fontWeight = if (node.bold) FontWeight.Bold else FontWeight.Normal,
                    color = color,
                    softWrap = false,
                )
            }
        }
        is MathNode.Fraction -> {
            val innerSize = (fontSize.value * 0.86f).coerceAtLeast(11f).sp
            Layout(
                content = {
                    Box(Modifier.padding(horizontal = 5.dp, vertical = 1.dp)) {
                        MathNodeView(node.numerator, innerSize, color, barColor)
                    }
                    Box(Modifier.fillMaxWidth()) {
                        HorizontalDivider(thickness = 1.4.dp, color = barColor, modifier = Modifier.fillMaxWidth())
                    }
                    Box(Modifier.padding(horizontal = 5.dp, vertical = 1.dp)) {
                        MathNodeView(node.denominator, innerSize, color, barColor)
                    }
                },
                modifier = Modifier.padding(horizontal = 3.dp),
            ) { measurables, constraints ->
                val loose = constraints.copy(minWidth = 0)
                val numP = measurables[0].measure(loose)
                val denP = measurables[2].measure(loose)
                val barW = maxOf(numP.width, denP.width)
                val barP = measurables[1].measure(loose.copy(minWidth = barW, maxWidth = barW))
                val totalH = numP.height + barP.height + denP.height
                val axisY = numP.height + barP.height / 2
                layout(barW, totalH, alignmentLines = mapOf(MathAxisLine to axisY)) {
                    numP.placeRelative((barW - numP.width) / 2, 0)
                    barP.placeRelative(0, numP.height)
                    denP.placeRelative((barW - denP.width) / 2, numP.height + barP.height)
                }
            }
        }
        is MathNode.Sqrt -> {
            val indexSize = (fontSize.value * 0.68f).coerceAtLeast(9f).sp
            Layout(
                content = {
                    Box { node.index?.let { MathNodeView(it, indexSize, color, barColor) } }
                    Box(modifier = Modifier.padding(top = 2.dp)) {
                        Canvas(modifier = Modifier.matchParentSize()) {
                            val w = size.width
                            val h = size.height
                            val hookX = 11.dp.toPx().coerceAtMost(w * 0.25f)
                            val stroke = Stroke(width = 1.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                            val p = Path().apply {
                                moveTo(1.dp.toPx(), h * 0.56f)
                                lineTo(hookX * 0.42f, h * 0.88f)
                                lineTo(hookX, 2.dp.toPx())
                                lineTo(w - 1.dp.toPx(), 2.dp.toPx())
                            }
                            drawPath(p, color = barColor, style = stroke)
                        }
                        Box(modifier = Modifier.padding(start = 13.dp, top = 5.dp, end = 4.dp, bottom = 2.dp)) {
                            MathNodeView(node.radicand, fontSize, color, barColor)
                        }
                    }
                },
            ) { measurables, constraints ->
                val loose = constraints.copy(minWidth = 0)
                val idxP = measurables[0].measure(loose)
                val radP = measurables[1].measure(loose)
                val topRoofPx = 7.dp.roundToPx()
                val radAxis = topRoofPx + (radP.height - topRoofPx) / 2
                val idxW = if (node.index != null) idxP.width + 1.dp.roundToPx() else 0
                layout(idxW + radP.width, radP.height, alignmentLines = mapOf(MathAxisLine to radAxis)) {
                    if (node.index != null) {
                        idxP.placeRelative(0, (radP.height * 0.25f).toInt().coerceAtMost((radP.height - idxP.height).coerceAtLeast(0)))
                    }
                    radP.placeRelative(idxW, 0)
                }
            }
        }
        is MathNode.Script -> {
            val scriptSize = (fontSize.value * 0.72f).coerceAtLeast(10f).sp
            Layout(
                content = {
                    Box { MathNodeView(node.base, fontSize, color, barColor) }
                    Box { node.sup?.let { MathNodeView(it, scriptSize, color, barColor) } }
                    Box { node.sub?.let { MathNodeView(it, scriptSize, color, barColor) } }
                },
            ) { measurables, constraints ->
                val loose = constraints.copy(minWidth = 0)
                val baseP = measurables[0].measure(loose)
                val supP = measurables[1].measure(loose)
                val subP = measurables[2].measure(loose)
                val supShift = if (node.sup != null) (supP.height * 0.45f).toInt() else 0
                val subShift = if (node.sub != null) (subP.height * 0.40f).toInt() else 0
                val width = baseP.width + maxOf(supP.width, subP.width)
                val height = maxOf(baseP.height + supShift + subShift, supP.height + subP.height + 2)
                val baseAxis = baseP[MathAxisLine].let { if (it != AlignmentLine.Unspecified) it else baseP.height / 2 }
                layout(width, height, alignmentLines = mapOf(MathAxisLine to (supShift + baseAxis))) {
                    baseP.placeRelative(0, supShift)
                    if (node.sup != null) {
                        supP.placeRelative(baseP.width, 0)
                    }
                    if (node.sub != null) {
                        val subY = (supShift + baseP.height - (subP.height * 0.55f).toInt()).coerceAtLeast(supP.height)
                        subP.placeRelative(baseP.width, subY.coerceAtMost(height - subP.height))
                    }
                }
            }
        }
        is MathNode.BigOp -> {
            val boundSize = (fontSize.value * 0.70f).coerceAtLeast(10f).sp
            val opSize = (fontSize.value * 1.35f).sp
            Layout(
                content = {
                    Box { node.upper?.let { MathNodeView(it, boundSize, color, barColor) } }
                    Text(
                        text = node.symbol,
                        fontSize = opSize,
                        fontFamily = FontFamily.Serif,
                        color = color,
                    )
                    Box { node.lower?.let { MathNodeView(it, boundSize, color, barColor) } }
                },
                modifier = Modifier.padding(horizontal = 3.dp),
            ) { measurables, constraints ->
                val loose = constraints.copy(minWidth = 0)
                val upperP = measurables[0].measure(loose)
                val opP = measurables[1].measure(loose)
                val lowerP = measurables[2].measure(loose)
                val w = maxOf(upperP.width, opP.width, lowerP.width)
                val upperH = if (node.upper != null) upperP.height else 0
                val lowerH = if (node.lower != null) lowerP.height else 0
                val h = upperH + opP.height + lowerH
                val axisY = upperH + opP.height / 2
                layout(w, h, alignmentLines = mapOf(MathAxisLine to axisY)) {
                    if (node.upper != null) upperP.placeRelative((w - upperP.width) / 2, 0)
                    opP.placeRelative((w - opP.width) / 2, upperH)
                    if (node.lower != null) lowerP.placeRelative((w - lowerP.width) / 2, upperH + opP.height)
                }
            }
        }
        is MathNode.Accent -> {
            val mark = when (node.kind) {
                "vec" -> "→"
                "hat" -> "ˆ"
                "dot" -> "·"
                else -> "¯"
            }
            Layout(
                content = {
                    Text(mark, fontSize = (fontSize.value * 0.75f).sp, color = color, lineHeight = 10.sp)
                    Box { MathNodeView(node.base, fontSize, color, barColor) }
                },
            ) { measurables, constraints ->
                val loose = constraints.copy(minWidth = 0)
                val markP = measurables[0].measure(loose)
                val baseP = measurables[1].measure(loose)
                val w = maxOf(markP.width, baseP.width)
                val baseAxis = baseP[MathAxisLine].let { if (it != AlignmentLine.Unspecified) it else baseP.height / 2 }
                layout(w, markP.height + baseP.height, alignmentLines = mapOf(MathAxisLine to (markP.height + baseAxis))) {
                    markP.placeRelative((w - markP.width) / 2, 0)
                    baseP.placeRelative((w - baseP.width) / 2, markP.height)
                }
            }
        }
        is MathNode.Delimited -> {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (node.left.isNotEmpty()) {
                    TallDelimiter(node.left, fontSize, color)
                }
                MathNodeView(node.body, fontSize, color, barColor)
                if (node.right.isNotEmpty()) {
                    TallDelimiter(node.right, fontSize, color)
                }
            }
        }
        is MathNode.Matrix -> {
            val cellSize = (fontSize.value * 0.90f).coerceAtLeast(12f).sp
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.height(IntrinsicSize.Min).padding(horizontal = 2.dp),
            ) {
                if (node.leftDelim.isNotEmpty()) {
                    TallBraceBar(node.leftDelim, barColor)
                }
                Column(
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                ) {
                    node.rows.forEach { row ->
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            row.forEach { cell ->
                                Box(contentAlignment = Alignment.Center) {
                                    MathNodeView(cell, cellSize, color, barColor)
                                }
                            }
                        }
                    }
                }
                if (node.rightDelim.isNotEmpty()) {
                    TallBraceBar(node.rightDelim, barColor)
                }
            }
        }
    }
}

@Composable
private fun TallDelimiter(symbol: String, fontSize: TextUnit, color: Color) {
    Text(
        text = symbol,
        fontSize = (fontSize.value * 1.15f).sp,
        fontFamily = FontFamily.Serif,
        color = color,
    )
}

@Composable
private fun TallBraceBar(delim: String, color: Color) {
    Canvas(modifier = Modifier.width(8.dp).fillMaxHeight()) {
        val w = size.width
        val h = size.height
        val stroke = Stroke(width = 1.6.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        val path = Path()
        when (delim) {
            "[" -> {
                path.moveTo(w * 0.85f, 1.dp.toPx())
                path.lineTo(w * 0.25f, 1.dp.toPx())
                path.lineTo(w * 0.25f, h - 1.dp.toPx())
                path.lineTo(w * 0.85f, h - 1.dp.toPx())
            }
            "]" -> {
                path.moveTo(w * 0.15f, 1.dp.toPx())
                path.lineTo(w * 0.75f, 1.dp.toPx())
                path.lineTo(w * 0.75f, h - 1.dp.toPx())
                path.lineTo(w * 0.15f, h - 1.dp.toPx())
            }
            "(" -> {
                path.moveTo(w * 0.85f, 1.dp.toPx())
                path.quadraticTo(0f, h * 0.5f, w * 0.85f, h - 1.dp.toPx())
            }
            ")" -> {
                path.moveTo(w * 0.15f, 1.dp.toPx())
                path.quadraticTo(w, h * 0.5f, w * 0.15f, h - 1.dp.toPx())
            }
            "{" -> {
                path.moveTo(w * 0.85f, 1.dp.toPx())
                path.quadraticTo(w * 0.35f, 2.dp.toPx(), w * 0.45f, h * 0.42f)
                path.lineTo(1.dp.toPx(), h * 0.5f)
                path.lineTo(w * 0.45f, h * 0.58f)
                path.quadraticTo(w * 0.35f, h - 2.dp.toPx(), w * 0.85f, h - 1.dp.toPx())
            }
            "}" -> {
                path.moveTo(w * 0.15f, 1.dp.toPx())
                path.quadraticTo(w * 0.65f, 2.dp.toPx(), w * 0.55f, h * 0.42f)
                path.lineTo(w - 1.dp.toPx(), h * 0.5f)
                path.lineTo(w * 0.55f, h * 0.58f)
                path.quadraticTo(w * 0.65f, h - 2.dp.toPx(), w * 0.15f, h - 1.dp.toPx())
            }
            "|", "‖" -> {
                path.moveTo(w * 0.5f, 1.dp.toPx())
                path.lineTo(w * 0.5f, h - 1.dp.toPx())
                if (delim == "‖") {
                    path.moveTo(w * 0.85f, 1.dp.toPx())
                    path.lineTo(w * 0.85f, h - 1.dp.toPx())
                }
            }
        }
        drawPath(path, color = color, style = stroke)
    }
}
