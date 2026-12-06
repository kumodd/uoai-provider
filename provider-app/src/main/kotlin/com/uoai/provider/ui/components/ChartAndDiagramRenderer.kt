package com.uoai.provider.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ShowChart
import androidx.compose.material.icons.rounded.AccountTree
import androidx.compose.material.icons.rounded.BarChart
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Functions
import androidx.compose.material.icons.rounded.PieChart
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.Locale
import kotlin.math.*

internal enum class ChartKind { BAR, LINE, AREA, PIE, DONUT }

internal data class ChartSeries(
    val name: String,
    val values: List<Double>,
)

internal sealed interface RichVisualSpec {
    val title: String?

    data class Chart(
        override val title: String?,
        val kind: ChartKind,
        val labels: List<String>,
        val series: List<ChartSeries>,
    ) : RichVisualSpec

    data class FunctionPlot(
        override val title: String?,
        val equations: List<Pair<String, String>>, // display label to expr
        val xMin: Double = -6.0,
        val xMax: Double = 6.0,
    ) : RichVisualSpec

    data class FlowchartNode(
        val id: String,
        val label: String,
        val shape: NodeShape = NodeShape.RECT,
        val level: Int = 0,
        val lane: Int = 0,
    )

    data class FlowchartEdge(
        val fromId: String,
        val toId: String,
        val label: String? = null,
        val dashed: Boolean = false,
    )

    enum class NodeShape { RECT, ROUNDED, DIAMOND, CIRCLE }

    data class Flowchart(
        override val title: String?,
        val horizontal: Boolean,
        val nodes: List<FlowchartNode>,
        val edges: List<FlowchartEdge>,
    ) : RichVisualSpec

    data class SequenceMessage(
        val from: String,
        val to: String,
        val text: String,
        val dashed: Boolean,
    )

    data class Sequence(
        override val title: String?,
        val participants: List<String>,
        val messages: List<SequenceMessage>,
    ) : RichVisualSpec
}

internal object RichVisualParser {
    private val CHART_LANGS = setOf("chart", "graph", "bar", "line", "pie", "donut", "plot", "mathplot", "function", "vega-lite")
    private val relaxedJson = Json { ignoreUnknownKeys = true; isLenient = true }

    fun isVisualFence(language: String?): Boolean {
        val norm = language?.trim()?.lowercase(Locale.US) ?: return false
        return norm == "mermaid" || norm in CHART_LANGS
    }

    fun parse(language: String?, rawBody: String): RichVisualSpec? {
        val lang = language?.trim()?.lowercase(Locale.US) ?: return null
        val body = rawBody.trim()
        if (body.isEmpty()) return null
        if (lang == "mermaid") return parseMermaid(body)
        if (lang in setOf("plot", "mathplot", "function")) {
            return parseFunctionPlot(body) ?: parseChart(body, lang)
        }
        return parseChart(body, lang) ?: parseFunctionPlot(body)
    }

    /** Extracts a bar/line chart from a numeric GFM table when possible. */
    fun fromNumericTable(headers: List<String>, rows: List<List<String>>): RichVisualSpec.Chart? {
        if (headers.size < 2 || rows.size < 2) return null
        val labels = rows.map { it.firstOrNull().orEmpty().trim() }
        if (labels.any { it.isEmpty() }) return null

        val seriesList = mutableListOf<ChartSeries>()
        for (colIdx in 1 until headers.size) {
            val parsed = rows.mapNotNull { row ->
                val raw = row.getOrNull(colIdx)?.trim().orEmpty()
                    .replace(",", "")
                    .removeSuffix("%")
                    .removePrefix("$")
                val numMatch = Regex("""^-?\d+(?:\.\d+)?""").find(raw)
                numMatch?.value?.toDoubleOrNull()
            }
            if (parsed.size == rows.size) {
                seriesList += ChartSeries(headers[colIdx].trim(), parsed)
            }
        }
        if (seriesList.isEmpty()) return null
        return RichVisualSpec.Chart(
            title = null,
            kind = ChartKind.BAR,
            labels = labels,
            series = seriesList,
        )
    }

    private fun parseChart(body: String, langHint: String): RichVisualSpec.Chart? {
        if (body.startsWith("{")) {
            parseJsonChart(body, langHint)?.let { return it }
        }
        // Parse key: value or YAML-lite chart blocks
        var title: String? = null
        var kind = when (langHint) {
            "line" -> ChartKind.LINE
            "pie" -> ChartKind.PIE
            "donut" -> ChartKind.DONUT
            else -> ChartKind.BAR
        }
        val labels = mutableListOf<String>()
        val values = mutableListOf<Double>()

        for (rawLine in body.lines()) {
            val line = rawLine.trim().removePrefix("-").removePrefix("*").trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val colonIdx = line.indexOf(':')
            if (colonIdx <= 0) continue
            val k = line.substring(0, colonIdx).trim()
            val v = line.substring(colonIdx + 1).trim()
            when (k.lowercase(Locale.US)) {
                "title" -> title = v.trim('"', '\'')
                "type", "kind" -> kind = parseChartKind(v, kind)
                else -> {
                    val num = Regex("""^-?\d+(?:\.\d+)?""").find(v.replace(",", ""))?.value?.toDoubleOrNull()
                    if (num != null) {
                        labels += k.trim('"', '\'')
                        values += num
                    }
                }
            }
        }
        if (labels.size >= 2 && values.size == labels.size) {
            return RichVisualSpec.Chart(
                title = title,
                kind = kind,
                labels = labels,
                series = listOf(ChartSeries(title ?: "Value", values)),
            )
        }
        return null
    }

    private fun parseJsonChart(body: String, langHint: String): RichVisualSpec.Chart? {
        val obj = runCatching { relaxedJson.parseToJsonElement(body).jsonObject }.getOrNull() ?: return null
        val typeStr = obj["type"]?.jsonPrimitive?.contentOrNull
            ?: obj["kind"]?.jsonPrimitive?.contentOrNull
            ?: langHint
        val kind = parseChartKind(typeStr, ChartKind.BAR)
        val title = obj["title"]?.jsonPrimitive?.contentOrNull
            ?: (obj["options"] as? JsonObject)?.get("title")?.jsonPrimitive?.contentOrNull

        // Chart.js nested `data: { labels: [...], datasets: [{ label, data }] }` format
        val dataObj = (obj["data"] as? JsonObject) ?: obj
        val labels = (dataObj["labels"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }
        val datasets = (dataObj["datasets"] as? JsonArray) ?: (obj["series"] as? JsonArray)

        if (labels != null && datasets != null && datasets.isNotEmpty()) {
            val series = datasets.mapIndexedNotNull { idx, elem ->
                val dsObj = elem as? JsonObject ?: return@mapIndexedNotNull null
                val name = dsObj["label"]?.jsonPrimitive?.contentOrNull
                    ?: dsObj["name"]?.jsonPrimitive?.contentOrNull
                    ?: "Series ${idx + 1}"
                val arr = (dsObj["data"] as? JsonArray) ?: (dsObj["values"] as? JsonArray) ?: return@mapIndexedNotNull null
                val nums = arr.mapNotNull { (it as? JsonPrimitive)?.doubleOrNull }
                if (nums.isEmpty()) null else ChartSeries(name, nums)
            }
            if (labels.isNotEmpty() && series.isNotEmpty()) {
                return RichVisualSpec.Chart(title, kind, labels, series)
            }
        }

        // Flat `{ labels: [...], values: [...] }`
        val flatValues = (dataObj["values"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.doubleOrNull }
        if (labels != null && flatValues != null && labels.isNotEmpty() && flatValues.isNotEmpty()) {
            return RichVisualSpec.Chart(
                title = title,
                kind = kind,
                labels = labels,
                series = listOf(ChartSeries(title ?: "Value", flatValues)),
            )
        }
        return null
    }

    private fun parseChartKind(raw: String, fallback: ChartKind): ChartKind = when (raw.trim().lowercase(Locale.US)) {
        "line" -> ChartKind.LINE
        "area" -> ChartKind.AREA
        "pie" -> ChartKind.PIE
        "donut", "doughnut" -> ChartKind.DONUT
        "bar", "column" -> ChartKind.BAR
        else -> fallback
    }

    private fun parseFunctionPlot(body: String): RichVisualSpec.FunctionPlot? {
        var title: String? = null
        var xMin = -6.0
        var xMax = 6.0
        val eqs = mutableListOf<Pair<String, String>>()

        for (raw in body.lines()) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#") || line.startsWith("//")) continue
            val lower = line.lowercase(Locale.US)
            when {
                lower.startsWith("title:") -> title = line.substringAfter(":").trim().trim('"')
                lower.startsWith("x:") || lower.startsWith("domain:") || lower.startsWith("range:") -> {
                    val nums = Regex("""-?\d+(?:\.\d+)?""").findAll(line).mapNotNull { it.value.toDoubleOrNull() }.toList()
                    if (nums.size >= 2 && nums[1] > nums[0]) {
                        xMin = nums[0]
                        xMax = nums[1]
                    }
                }
                else -> {
                    val expr = if (line.contains("=")) line.substringAfter("=").trim() else line
                    val label = if (line.contains("=")) line else "y = $line"
                    if (expr.isNotBlank() && MathExpressionEvaluator.isValid(expr)) {
                        eqs += label to expr
                    }
                }
            }
        }
        if (eqs.isEmpty()) return null
        return RichVisualSpec.FunctionPlot(title = title, equations = eqs, xMin = xMin, xMax = xMax)
    }

    /**
     * Converts a standalone single-variable LaTeX equation (such as `y = x^2` or
     * `y = \sin(x)`) into a [RichVisualSpec.FunctionPlot] when every symbol on the
     * right-hand side evaluates cleanly against `x`.
     */
    fun fromLatexEquation(rawLatex: String): RichVisualSpec.FunctionPlot? {
        val cleaned = rawLatex.trim()
            .replace("\n", " ")
            .replace("\\left", "")
            .replace("\\right", "")
            .replace("\\,", " ")
            .replace("\\;", " ")
            .replace("\\!", "")
            .replace("\\cdot", "*")
            .replace("\\times", "*")
            .replace("\\sin", "sin")
            .replace("\\cos", "cos")
            .replace("\\tan", "tan")
            .replace("\\ln", "ln")
            .replace("\\log", "log")
            .replace("\\exp", "exp")
            .replace("\\abs", "abs")
            .replace("\\pi", "pi")
            .replace(Regex("""\\frac\{([^{}]+)\}\{([^{}]+)\}"""), "($1)/($2)")
            .replace(Regex("""\\sqrt\{([^{}]+)\}"""), "sqrt($1)")
            .replace("{", "(")
            .replace("}", ")")
            .trim()
        val eqIdx = cleaned.indexOf('=')
        if (eqIdx <= 0) return null
        val lhs = cleaned.substring(0, eqIdx).trim().replace(" ", "").lowercase(Locale.US)
        val rhs = cleaned.substring(eqIdx + 1).trim()
        val validLhs = lhs == "y" || lhs.matches(Regex("""[fgh]\(x\)"""))
        if (!validLhs || !rhs.contains('x', ignoreCase = true) || rhs.contains('=') || rhs.contains('\\')) return null
        if (!MathExpressionEvaluator.isValid(rhs)) return null
        return RichVisualSpec.FunctionPlot(
            title = null,
            equations = listOf(cleaned to rhs),
            xMin = -6.0,
            xMax = 6.0,
        )
    }

    private fun parseMermaid(body: String): RichVisualSpec? {
        val lines = body.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("%%") }
        if (lines.isEmpty()) return null
        val header = lines.first().lowercase(Locale.US)

        if (header.startsWith("pie")) {
            var title: String? = null
            val labels = mutableListOf<String>()
            val vals = mutableListOf<Double>()
            val afterTitle = lines.first().drop(3).trim()
            if (afterTitle.startsWith("title ", ignoreCase = true)) title = afterTitle.drop(6).trim()
            for (line in lines.drop(1)) {
                if (line.startsWith("title ", ignoreCase = true)) {
                    title = line.drop(6).trim()
                } else {
                    val m = Regex("""^"?([^":]+)"?\s*:\s*(-?\d+(?:\.\d+)?)""").find(line)
                    if (m != null) {
                        val num = m.groupValues[2].toDoubleOrNull()
                        if (num != null) {
                            labels += m.groupValues[1].trim()
                            vals += num
                        }
                    }
                }
            }
            if (labels.isNotEmpty()) {
                return RichVisualSpec.Chart(
                    title = title,
                    kind = ChartKind.PIE,
                    labels = labels,
                    series = listOf(ChartSeries(title ?: "Share", vals)),
                )
            }
            return null
        }

        if (header.startsWith("sequencediagram")) {
            val participants = linkedSetOf<String>()
            val msgs = mutableListOf<RichVisualSpec.SequenceMessage>()
            for (line in lines.drop(1)) {
                if (line.startsWith("participant ", ignoreCase = true) || line.startsWith("actor ", ignoreCase = true)) {
                    val name = line.substringAfter(" ").substringBefore(" as ").trim()
                    if (name.isNotEmpty()) participants += name
                    continue
                }
                val m = Regex("""^([A-Za-z0-9_ .-]+?)\s*(-->>|->>|-->|->)\s*([A-Za-z0-9_ .-]+?)\s*:\s*(.*)$""").find(line)
                if (m != null) {
                    val from = m.groupValues[1].trim()
                    val arrow = m.groupValues[2]
                    val to = m.groupValues[3].trim()
                    val msg = m.groupValues[4].trim()
                    participants += from
                    participants += to
                    msgs += RichVisualSpec.SequenceMessage(from, to, msg, dashed = arrow.startsWith("--"))
                }
            }
            if (participants.isNotEmpty() && msgs.isNotEmpty()) {
                return RichVisualSpec.Sequence(title = "Sequence Diagram", participants = participants.toList(), messages = msgs)
            }
            return null
        }

        if (header.startsWith("flowchart") || header.startsWith("graph")) {
            val horizontal = header.contains(" lr") || header.contains(" rl")
            val nodeLabels = linkedMapOf<String, Pair<String, RichVisualSpec.NodeShape>>()
            val edges = mutableListOf<RichVisualSpec.FlowchartEdge>()

            fun registerNode(token: String): String {
                val t = token.trim().trimEnd(';')
                val match = Regex("""^([A-Za-z0-9_-]+)\s*(.*)$""").find(t) ?: return t
                val id = match.groupValues[1]
                val spec = match.groupValues[2].trim()
                if (spec.isNotEmpty()) {
                    val (label, shape) = when {
                        spec.startsWith("((") && spec.endsWith("))") -> spec.drop(2).dropLast(2) to RichVisualSpec.NodeShape.CIRCLE
                        spec.startsWith("{") && spec.endsWith("}") -> spec.drop(1).dropLast(1) to RichVisualSpec.NodeShape.DIAMOND
                        spec.startsWith("[") && spec.endsWith("]") -> spec.drop(1).dropLast(1) to RichVisualSpec.NodeShape.RECT
                        spec.startsWith("(") && spec.endsWith(")") -> spec.drop(1).dropLast(1) to RichVisualSpec.NodeShape.ROUNDED
                        else -> spec.trim('"', '[', ']', '(', ')') to RichVisualSpec.NodeShape.ROUNDED
                    }
                    nodeLabels[id] = label.trim('"') to shape
                } else if (!nodeLabels.containsKey(id)) {
                    nodeLabels[id] = id to RichVisualSpec.NodeShape.ROUNDED
                }
                return id
            }

            val pipeAfterRegex = Regex("""^(.+?)\s*(-\.->|-->|==>|---)\s*\|([^|]+)\|\s*(.+)$""")
            val textMidRegex = Regex("""^(.+?)\s*(?:--\|([^|]+)\|-->|---\|([^|]+)\|---|--\s+(.+?)\s+-->|-\.\s+(.+?)\s+\.->|==\s+(.+?)\s+==>)\s*(.+)$""")
            val plainEdgeRegex = Regex("""^(.+?)\s*(-\.->|-->|==>|---)\s*(.+)$""")
            for (line in lines.drop(1)) {
                val cleanLine = line.trimEnd(';')
                if (cleanLine.startsWith("subgraph", ignoreCase = true) ||
                    cleanLine.equals("end", ignoreCase = true) ||
                    cleanLine.startsWith("style ", ignoreCase = true) ||
                    cleanLine.startsWith("classDef ", ignoreCase = true)
                ) continue
                val pipeAfter = pipeAfterRegex.find(cleanLine)
                val textMid = if (pipeAfter == null) textMidRegex.find(cleanLine) else null
                val plain = if (pipeAfter == null && textMid == null) plainEdgeRegex.find(cleanLine) else null
                when {
                    pipeAfter != null -> {
                        val fromId = registerNode(pipeAfter.groupValues[1])
                        val connector = pipeAfter.groupValues[2]
                        val label = pipeAfter.groupValues[3].trim().takeIf { it.isNotEmpty() }
                        val toId = registerNode(pipeAfter.groupValues[4])
                        edges += RichVisualSpec.FlowchartEdge(
                            fromId = fromId,
                            toId = toId,
                            label = label,
                            dashed = connector.contains("."),
                        )
                    }
                    textMid != null -> {
                        val fromId = registerNode(textMid.groupValues[1])
                        val label = listOf(2, 3, 4, 5, 6)
                            .firstNotNullOfOrNull { idx -> textMid.groupValues[idx].trim().takeIf { it.isNotEmpty() } }
                        val toId = registerNode(textMid.groupValues[7])
                        val isDashed = cleanLine.contains("-.") || cleanLine.contains(".->")
                        edges += RichVisualSpec.FlowchartEdge(fromId, toId, label, dashed = isDashed)
                    }
                    plain != null -> {
                        val fromId = registerNode(plain.groupValues[1])
                        val connector = plain.groupValues[2]
                        val toId = registerNode(plain.groupValues[3])
                        edges += RichVisualSpec.FlowchartEdge(fromId, toId, label = null, dashed = connector.contains("."))
                    }
                    cleanLine.contains('[') || cleanLine.contains('(') || cleanLine.contains('{') -> {
                        registerNode(cleanLine)
                    }
                }
            }

            if (nodeLabels.isNotEmpty()) {
                // Topological BFS layering so nodes arrange cleanly without overlapping
                val inDegree = nodeLabels.keys.associateWith { 0 }.toMutableMap()
                edges.forEach { e -> inDegree[e.toId] = (inDegree[e.toId] ?: 0) + 1 }
                val levelMap = nodeLabels.keys.associateWith { 0 }.toMutableMap()
                val queue = ArrayDeque(nodeLabels.keys.filter { (inDegree[it] ?: 0) == 0 })
                val visitedCount = mutableMapOf<String, Int>()
                if (queue.isEmpty()) nodeLabels.keys.firstOrNull()?.let { queue.addLast(it) }
                while (queue.isNotEmpty()) {
                    val u = queue.removeFirst()
                    val lvl = levelMap[u] ?: 0
                    for (e in edges) {
                        if (e.fromId == u) {
                            val cand = lvl + 1
                            if (cand > (levelMap[e.toId] ?: 0) && (visitedCount[e.toId] ?: 0) < nodeLabels.size) {
                                levelMap[e.toId] = cand
                                visitedCount[e.toId] = (visitedCount[e.toId] ?: 0) + 1
                                queue.addLast(e.toId)
                            }
                        }
                    }
                }
                val laneCounters = mutableMapOf<Int, Int>()
                val nodes = nodeLabels.entries.map { (id, pair) ->
                    val lvl = levelMap[id] ?: 0
                    val lane = laneCounters.getOrDefault(lvl, 0)
                    laneCounters[lvl] = lane + 1
                    RichVisualSpec.FlowchartNode(id, pair.first, pair.second, lvl, lane)
                }
                return RichVisualSpec.Flowchart(title = null, horizontal = horizontal, nodes = nodes, edges = edges)
            }
        }
        return null
    }
}

/** Pure-Kotlin mathematical expression parser and evaluator for live `y = f(x)` plotting. */
internal object MathExpressionEvaluator {
    fun isValid(expr: String): Boolean = runCatching { evaluate(expr, 1.0) }.isSuccess

    fun evaluate(expr: String, x: Double): Double {
        val tokens = tokenize(expr)
        val parser = ExprParser(tokens, x)
        val result = parser.parseExpression()
        if (parser.hasMore()) error("Unexpected trailing token")
        return result
    }

    private fun tokenize(expr: String): List<String> {
        val out = mutableListOf<String>()
        var i = 0
        while (i < expr.length) {
            val c = expr[i]
            when {
                c.isWhitespace() -> i++
                c.isDigit() || c == '.' -> {
                    val start = i
                    while (i < expr.length && (expr[i].isDigit() || expr[i] == '.')) i++
                    out += expr.substring(start, i)
                }
                c.isLetter() -> {
                    val start = i
                    while (i < expr.length && (expr[i].isLetterOrDigit() || expr[i] == '_')) i++
                    out += expr.substring(start, i).lowercase(Locale.US)
                }
                c in charArrayOf('+', '-', '*', '/', '^', '(', ')') -> {
                    out += c.toString()
                    i++
                }
                else -> i++
            }
        }
        // Insert implicit `*` (e.g., 2 x -> 2 * x, x (x+1) -> x * (x+1), ) x -> ) * x)
        val withMul = mutableListOf<String>()
        for (idx in out.indices) {
            val cur = out[idx]
            if (idx > 0) {
                val prev = out[idx - 1]
                val prevIsVal = prev == ")" || prev.first().isDigit() || prev in setOf("x", "pi", "e")
                val curStartsVal = cur == "(" || cur.first().isLetter() || cur.first().isDigit()
                val prevIsFunc = prev in setOf("sin", "cos", "tan", "asin", "acos", "atan", "sqrt", "cbrt", "abs", "ln", "log", "log2", "exp", "floor", "ceil", "round")
                if (prevIsVal && curStartsVal && !prevIsFunc) {
                    withMul += "*"
                }
            }
            withMul += cur
        }
        return withMul
    }

    private class ExprParser(private val tokens: List<String>, private val xVal: Double) {
        private var pos = 0

        fun hasMore(): Boolean = pos < tokens.size

        fun parseExpression(): Double {
            var v = parseTerm()
            while (pos < tokens.size && (tokens[pos] == "+" || tokens[pos] == "-")) {
                val op = tokens[pos++]
                val rhs = parseTerm()
                v = if (op == "+") v + rhs else v - rhs
            }
            return v
        }

        private fun parseTerm(): Double {
            var v = parsePower()
            while (pos < tokens.size && (tokens[pos] == "*" || tokens[pos] == "/")) {
                val op = tokens[pos++]
                val rhs = parsePower()
                v = if (op == "*") v * rhs else v / rhs
            }
            return v
        }

        private fun parsePower(): Double {
            val base = parseUnary()
            return if (pos < tokens.size && tokens[pos] == "^") {
                pos++
                base.pow(parsePower())
            } else {
                base
            }
        }

        private fun parseUnary(): Double = when (tokens.getOrNull(pos)) {
            "+" -> { pos++; parseUnary() }
            "-" -> { pos++; -parseUnary() }
            else -> parsePrimary()
        }

        private fun parsePrimary(): Double {
            val tok = tokens.getOrNull(pos++) ?: error("Unexpected end")
            if (tok == "(") {
                val v = parseExpression()
                if (tokens.getOrNull(pos) == ")") pos++
                return v
            }
            tok.toDoubleOrNull()?.let { return it }
            return when (tok) {
                "x" -> xVal
                "pi" -> PI
                "e" -> E
                "sin" -> sin(parseArg())
                "cos" -> cos(parseArg())
                "tan" -> tan(parseArg())
                "asin" -> asin(parseArg())
                "acos" -> acos(parseArg())
                "atan" -> atan(parseArg())
                "sqrt" -> sqrt(parseArg())
                "cbrt" -> Math.cbrt(parseArg())
                "abs" -> abs(parseArg())
                "ln" -> ln(parseArg())
                "log" -> log10(parseArg())
                "log2" -> log2(parseArg())
                "exp" -> exp(parseArg())
                "floor" -> floor(parseArg())
                "ceil" -> ceil(parseArg())
                "round" -> round(parseArg())
                else -> error("Unknown token: $tok")
            }
        }

        private fun parseArg(): Double = if (tokens.getOrNull(pos) == "(") {
            pos++
            val v = parseExpression()
            if (tokens.getOrNull(pos) == ")") pos++
            v
        } else {
            parsePower()
        }
    }
}

private val SERIES_PALETTE = listOf(
    Color(0xFF0A84FF),
    Color(0xFF10B981),
    Color(0xFFF59E0B),
    Color(0xFFEC4899),
    Color(0xFF8B5CF6),
    Color(0xFF06B6D4),
)

@Composable
internal fun RichVisualCard(
    spec: RichVisualSpec,
    rawSource: String,
    kindLabel: String,
    modifier: Modifier = Modifier,
) {
    var showSource by remember(rawSource) { mutableStateOf(false) }
    var animateTrigger by remember(spec) { mutableStateOf(false) }
    LaunchedEffect(spec) { animateTrigger = true }
    val animProgress by animateFloatAsState(
        targetValue = if (animateTrigger) 1f else 0f,
        animationSpec = tween(durationMillis = 620, easing = FastOutSlowInEasing),
        label = "visual_reveal",
    )

    @Suppress("DEPRECATION")
    val clipboard = LocalClipboardManager.current
    var copied by remember(rawSource) { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            delay(1400L)
            copied = false
        }
    }

    val headerIcon = when (spec) {
        is RichVisualSpec.Chart -> when (spec.kind) {
            ChartKind.PIE, ChartKind.DONUT -> Icons.Rounded.PieChart
            ChartKind.LINE, ChartKind.AREA -> Icons.AutoMirrored.Rounded.ShowChart
            ChartKind.BAR -> Icons.Rounded.BarChart
        }
        is RichVisualSpec.FunctionPlot -> Icons.Rounded.Functions
        is RichVisualSpec.Flowchart, is RichVisualSpec.Sequence -> Icons.Rounded.AccountTree
    }

    DisableSelection {
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            shape = RoundedCornerShape(12.dp),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = modifier.fillMaxWidth().animateContentSize(),
        ) {
            Column {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(headerIcon, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(16.dp))
                    Text(
                        text = spec.title?.takeIf { it.isNotBlank() } ?: kindLabel,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(onClick = { showSource = !showSource }, modifier = Modifier.size(28.dp)) {
                        Icon(
                            Icons.Rounded.Code,
                            contentDescription = "Toggle source",
                            tint = if (showSource) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(15.dp),
                        )
                    }
                    IconButton(
                        onClick = {
                            clipboard.setText(AnnotatedString(rawSource))
                            copied = true
                        },
                        modifier = Modifier.size(28.dp),
                    ) {
                        Icon(
                            if (copied) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                            contentDescription = "Copy source",
                            tint = if (copied) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(15.dp),
                        )
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                Box(modifier = Modifier.fillMaxWidth().padding(12.dp)) {
                    when (spec) {
                        is RichVisualSpec.Chart -> ChartCanvas(spec, animProgress)
                        is RichVisualSpec.FunctionPlot -> FunctionPlotCanvas(spec, animProgress)
                        is RichVisualSpec.Flowchart -> FlowchartCanvas(spec, animProgress)
                        is RichVisualSpec.Sequence -> SequenceDiagramCanvas(spec, animProgress)
                    }
                }

                AnimatedVisibility(visible = showSource) {
                    Column {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        Text(
                            text = rawSource,
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState())
                                .padding(12.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun ChartCanvas(spec: RichVisualSpec.Chart, progress: Float) {
    val textMeasurer = rememberTextMeasurer()
    val labelColor = MaterialTheme.colorScheme.onSurfaceVariant
    val valueColor = MaterialTheme.colorScheme.onSurface
    val holeColor = MaterialTheme.colorScheme.surfaceContainerHigh
    val gridColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f)
    val labelStyle = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp)

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (spec.kind == ChartKind.PIE || spec.kind == ChartKind.DONUT) {
            val values = spec.series.firstOrNull()?.values.orEmpty()
            val total = values.sumOf { it.coerceAtLeast(0.0) }.takeIf { it > 0.0 } ?: 1.0
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Canvas(modifier = Modifier.size(144.dp)) {
                    var startAngle = -90f
                    val sweepTotal = 360f * progress
                    var consumed = 0f
                    values.forEachIndexed { idx, v ->
                        val slice = ((v.coerceAtLeast(0.0) / total) * 360.0).toFloat()
                        val drawSweep = (sweepTotal - consumed).coerceIn(0f, slice)
                        if (drawSweep > 0f) {
                            drawArc(
                                color = SERIES_PALETTE[idx % SERIES_PALETTE.size],
                                startAngle = startAngle,
                                sweepAngle = drawSweep,
                                useCenter = true,
                                size = size,
                            )
                            if (spec.kind == ChartKind.DONUT) {
                                // Overlay inner cutout handled cleanly outside loop
                            }
                        }
                        startAngle += slice
                        consumed += slice
                    }
                    if (spec.kind == ChartKind.DONUT) {
                        val r = size.minDimension * 0.28f
                        drawCircle(color = holeColor, radius = r)
                    }
                }
                Column(verticalArrangement = Arrangement.spacedBy(5.dp), modifier = Modifier.weight(1f)) {
                    spec.labels.forEachIndexed { idx, lbl ->
                        val v = values.getOrElse(idx) { 0.0 }
                        val pct = (v.coerceAtLeast(0.0) / total * 100.0)
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Surface(
                                color = SERIES_PALETTE[idx % SERIES_PALETTE.size],
                                shape = CircleShape,
                                modifier = Modifier.size(9.dp),
                            ) {}
                            Text(
                                text = "$lbl (${formatCompactNumber(v)} · ${String.format(Locale.US, "%.0f%%", pct)})",
                                style = MaterialTheme.typography.labelSmall,
                                color = valueColor,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        } else {
            val allVals = spec.series.flatMap { it.values }
            val minVal = minOf(0.0, allVals.minOrNull() ?: 0.0)
            val maxVal = maxOf(1.0, allVals.maxOrNull() ?: 1.0)
            val span = (maxVal - minVal).takeIf { it > 1e-9 } ?: 1.0

            val barAreaWidth = maxOf(300, spec.labels.size * (spec.series.size * 24 + 28)).dp
            Box(modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                Canvas(modifier = Modifier.width(barAreaWidth).height(185.dp)) {
                    val leftPad = 38.dp.toPx()
                    val rightPad = 14.dp.toPx()
                    val topPad = 16.dp.toPx()
                    val bottomPad = 28.dp.toPx()
                    val plotW = (size.width - leftPad - rightPad).coerceAtLeast(40f)
                    val plotH = (size.height - topPad - bottomPad).coerceAtLeast(40f)

                    // Horizontal grid & Y tick labels
                    for (step in 0..4) {
                        val frac = step / 4f
                        val y = topPad + plotH * (1f - frac)
                        drawLine(gridColor, Offset(leftPad, y), Offset(leftPad + plotW, y), strokeWidth = 1.dp.toPx())
                        val tickVal = minVal + span * frac
                        val measured = textMeasurer.measure(formatCompactNumber(tickVal), style = labelStyle)
                        drawText(
                            measured,
                            color = labelColor,
                            topLeft = Offset((leftPad - measured.size.width - 4.dp.toPx()).coerceAtLeast(0f), y - measured.size.height / 2f),
                        )
                    }

                    val zeroY = topPad + plotH * ((maxVal / span).toFloat()).coerceIn(0f, 1f)
                    val count = spec.labels.size.coerceAtLeast(1)
                    val slotW = plotW / count

                    if (spec.kind == ChartKind.BAR) {
                        val sCount = spec.series.size.coerceAtLeast(1)
                        val groupW = slotW * 0.68f
                        val singleW = (groupW / sCount).coerceIn(6.dp.toPx(), 34.dp.toPx())
                        spec.labels.forEachIndexed { idx, lbl ->
                            val slotCenterX = leftPad + slotW * (idx + 0.5f)
                            val totalBarsW = singleW * sCount + 2.dp.toPx() * (sCount - 1)
                            val startX = slotCenterX - totalBarsW / 2f
                            spec.series.forEachIndexed { sIdx, s ->
                                val valD = s.values.getOrElse(idx) { 0.0 }
                                val targetY = topPad + plotH * (((maxVal - valD) / span).toFloat()).coerceIn(0f, 1f)
                                val topY = minOf(zeroY, zeroY + (targetY - zeroY) * progress)
                                val barH = abs((targetY - zeroY) * progress)
                                val barX = startX + sIdx * (singleW + 2.dp.toPx())
                                val c = SERIES_PALETTE[sIdx % SERIES_PALETTE.size]
                                drawRoundRect(
                                    color = c,
                                    topLeft = Offset(barX, topY),
                                    size = Size(singleW, barH.coerceAtLeast(2f)),
                                    cornerRadius = CornerRadius(4.dp.toPx(), 4.dp.toPx()),
                                )
                            }
                            val m = textMeasurer.measure(lbl.take(10), style = labelStyle)
                            drawText(
                                m,
                                color = labelColor,
                                topLeft = Offset((slotCenterX - m.size.width / 2f).coerceIn(0f, size.width - m.size.width), topPad + plotH + 6.dp.toPx()),
                            )
                        }
                    } else {
                        // LINE / AREA
                        spec.series.forEachIndexed { sIdx, s ->
                            val c = SERIES_PALETTE[sIdx % SERIES_PALETTE.size]
                            val pts = spec.labels.indices.map { idx ->
                                val x = leftPad + slotW * (idx + 0.5f)
                                val v = s.values.getOrElse(idx) { 0.0 }
                                val y = topPad + plotH * (((maxVal - v) / span).toFloat()).coerceIn(0f, 1f)
                                Offset(x, y)
                            }
                            val visibleCount = (pts.size * progress).coerceAtLeast(1f)
                            val path = Path()
                            val fillPath = Path()
                            pts.forEachIndexed { i, pt ->
                                if (i == 0) {
                                    path.moveTo(pt.x, pt.y)
                                    fillPath.moveTo(pt.x, zeroY)
                                    fillPath.lineTo(pt.x, pt.y)
                                } else if (i <= visibleCount) {
                                    path.lineTo(pt.x, pt.y)
                                    fillPath.lineTo(pt.x, pt.y)
                                }
                            }
                            if (spec.kind == ChartKind.AREA && pts.isNotEmpty()) {
                                val lastPt = pts[minOf(pts.lastIndex, visibleCount.toInt())]
                                fillPath.lineTo(lastPt.x, zeroY)
                                fillPath.close()
                                drawPath(
                                    fillPath,
                                    brush = Brush.verticalGradient(listOf(c.copy(alpha = 0.28f), c.copy(alpha = 0.02f))),
                                )
                            }
                            drawPath(path, color = c, style = Stroke(width = 2.4.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
                            pts.forEachIndexed { i, pt ->
                                if (i <= visibleCount) {
                                    drawCircle(c, radius = 3.8.dp.toPx(), center = pt)
                                }
                            }
                        }
                        spec.labels.forEachIndexed { idx, lbl ->
                            val cx = leftPad + slotW * (idx + 0.5f)
                            val m = textMeasurer.measure(lbl.take(10), style = labelStyle)
                            drawText(m, color = labelColor, topLeft = Offset((cx - m.size.width / 2f).coerceIn(0f, size.width - m.size.width), topPad + plotH + 6.dp.toPx()))
                        }
                    }
                }
            }
            if (spec.series.size > 1) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.horizontalScroll(rememberScrollState())) {
                    spec.series.forEachIndexed { idx, s ->
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            Surface(color = SERIES_PALETTE[idx % SERIES_PALETTE.size], shape = CircleShape, modifier = Modifier.size(8.dp)) {}
                            Text(s.name, style = MaterialTheme.typography.labelSmall, color = valueColor)
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun FunctionPlotCanvas(spec: RichVisualSpec.FunctionPlot, progress: Float) {
    val textMeasurer = rememberTextMeasurer()
    val axisColor = MaterialTheme.colorScheme.onSurfaceVariant
    val gridColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
    val labelStyle = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp)

    val sampled = remember(spec) {
        val steps = 180
        spec.equations.map { (lbl, expr) ->
            val pts = ArrayList<Pair<Double, Double?>>(steps + 1)
            for (i in 0..steps) {
                val x = spec.xMin + (spec.xMax - spec.xMin) * (i.toDouble() / steps)
                val y = runCatching { MathExpressionEvaluator.evaluate(expr, x) }.getOrNull()
                    ?.takeIf { it.isFinite() && abs(it) < 1e4 }
                pts += x to y
            }
            lbl to pts
        }
    }

    val allFiniteY = remember(sampled) {
        sampled.flatMap { it.second }.mapNotNull { it.second }.let { ys ->
            if (ys.isEmpty()) listOf(-1.0, 1.0)
            else {
                val sorted = ys.sorted()
                val lo = sorted[(sorted.size * 0.03).toInt()]
                val hi = sorted[((sorted.size - 1) * 0.97).toInt()]
                listOf(minOf(-0.5, lo), maxOf(0.5, hi))
            }
        }
    }
    val yMin = allFiniteY.first()
    val yMax = allFiniteY.last().let { if (it - yMin < 1e-4) yMin + 2.0 else it }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Canvas(modifier = Modifier.fillMaxWidth().height(190.dp)) {
            val leftPad = 36.dp.toPx()
            val rightPad = 12.dp.toPx()
            val topPad = 10.dp.toPx()
            val bottomPad = 24.dp.toPx()
            val w = (size.width - leftPad - rightPad).coerceAtLeast(40f)
            val h = (size.height - topPad - bottomPad).coerceAtLeast(40f)

            for (i in 0..4) {
                val frac = i / 4f
                val gx = leftPad + w * frac
                val gy = topPad + h * (1f - frac)
                drawLine(gridColor, Offset(gx, topPad), Offset(gx, topPad + h), strokeWidth = 1.dp.toPx())
                drawLine(gridColor, Offset(leftPad, gy), Offset(leftPad + w, gy), strokeWidth = 1.dp.toPx())

                val xTick = spec.xMin + (spec.xMax - spec.xMin) * frac
                val yTick = yMin + (yMax - yMin) * frac
                val xm = textMeasurer.measure(formatCompactNumber(xTick), style = labelStyle)
                val ym = textMeasurer.measure(formatCompactNumber(yTick), style = labelStyle)
                drawText(xm, color = axisColor, topLeft = Offset((gx - xm.size.width / 2f).coerceIn(0f, size.width - xm.size.width), topPad + h + 4.dp.toPx()))
                drawText(ym, color = axisColor, topLeft = Offset((leftPad - ym.size.width - 4.dp.toPx()).coerceAtLeast(0f), gy - ym.size.height / 2f))
            }

            // Draw X=0 and Y=0 coordinate axes if in range
            if (0.0 in spec.xMin..spec.xMax) {
                val axX = leftPad + w * (((0.0 - spec.xMin) / (spec.xMax - spec.xMin)).toFloat())
                drawLine(axisColor.copy(alpha = 0.7f), Offset(axX, topPad), Offset(axX, topPad + h), strokeWidth = 1.5.dp.toPx())
            }
            if (0.0 in yMin..yMax) {
                val axY = topPad + h * (((yMax - 0.0) / (yMax - yMin)).toFloat())
                drawLine(axisColor.copy(alpha = 0.7f), Offset(leftPad, axY), Offset(leftPad + w, axY), strokeWidth = 1.5.dp.toPx())
            }

            sampled.forEachIndexed { idx, (_, pts) ->
                val color = SERIES_PALETTE[idx % SERIES_PALETTE.size]
                val maxIndex = (pts.size * progress).toInt()
                val path = Path()
                var penDown = false
                var prevYVal: Double? = null
                for (i in 0 until minOf(pts.size, maxIndex + 1)) {
                    val (xv, yv) = pts[i]
                    if (yv == null || yv !in (yMin - (yMax - yMin) * 0.3)..(yMax + (yMax - yMin) * 0.3) ||
                        (prevYVal != null && abs(yv - prevYVal) > (yMax - yMin) * 0.65)
                    ) {
                        penDown = false
                        prevYVal = yv
                        continue
                    }
                    val px = leftPad + w * (((xv - spec.xMin) / (spec.xMax - spec.xMin)).toFloat())
                    val py = topPad + h * (((yMax - yv) / (yMax - yMin)).toFloat())
                    if (!penDown) {
                        path.moveTo(px, py)
                        penDown = true
                    } else {
                        path.lineTo(px, py)
                    }
                    prevYVal = yv
                }
                drawPath(path, color = color, style = Stroke(width = 2.4.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.horizontalScroll(rememberScrollState())) {
            sampled.forEachIndexed { idx, (lbl, _) ->
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Surface(color = SERIES_PALETTE[idx % SERIES_PALETTE.size], shape = CircleShape, modifier = Modifier.size(8.dp)) {}
                    Text(lbl, style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace))
                }
            }
        }
    }
}

@Composable
private fun FlowchartCanvas(spec: RichVisualSpec.Flowchart, progress: Float) {
    val textMeasurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val primary = MaterialTheme.colorScheme.primary
    val nodeFill = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f)
    val textColor = MaterialTheme.colorScheme.onPrimaryContainer
    val edgeColor = MaterialTheme.colorScheme.onSurfaceVariant
    val badgeBg = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.92f)
    val labelStyle = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium)

    val maxLevel = (spec.nodes.maxOfOrNull { it.level } ?: 0) + 1
    val maxLane = (spec.nodes.groupBy { it.level }.maxOfOrNull { it.value.size } ?: 1)

    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val availableW = maxWidth
        val gapX = if (spec.horizontal && maxLevel == 3) 20.dp else 30.dp
        val gapY = 30.dp
        val nodeW = if (spec.horizontal && maxLevel in 2..3) {
            ((availableW - 16.dp - gapX * (maxLevel - 1)) / maxLevel).coerceIn(92.dp, 132.dp)
        } else {
            124.dp
        }
        val nodeH = 46.dp
        val canvasW = if (spec.horizontal) {
            maxOf(availableW, nodeW * maxLevel + gapX * (maxLevel - 1) + 16.dp)
        } else {
            maxOf(availableW, nodeW * maxLane + 18.dp * (maxLane - 1) + 20.dp)
        }
        val canvasH = if (spec.horizontal) {
            maxOf(130.dp, nodeH * maxLane + 18.dp * (maxLane - 1) + 24.dp)
        } else {
            (nodeH * maxLevel + gapY * (maxLevel - 1) + 20.dp)
        }

        Box(modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
            Canvas(modifier = Modifier.width(canvasW).height(canvasH)) {
                val nw = with(density) { nodeW.toPx() }
                val nh = with(density) { nodeH.toPx() }
                val gx = with(density) { gapX.toPx() }
                val gy = with(density) { gapY.toPx() }

                val rects = mutableMapOf<String, Pair<Offset, Size>>()
                val nodesByLevel = spec.nodes.groupBy { it.level }
                val horizontalTotalW = maxLevel * nw + (maxLevel - 1).coerceAtLeast(0) * gx
                val startHorizX = ((size.width - horizontalTotalW) / 2f).coerceAtLeast(8.dp.toPx())
                for ((lvl, rowNodes) in nodesByLevel) {
                    rowNodes.forEachIndexed { laneIdx, node ->
                        val x = if (spec.horizontal) {
                            startHorizX + lvl * (nw + gx)
                        } else {
                            val totalW = rowNodes.size * nw + (rowNodes.size - 1) * 18.dp.toPx()
                            val startX = ((size.width - totalW) / 2f).coerceAtLeast(10.dp.toPx())
                            startX + laneIdx * (nw + 18.dp.toPx())
                        }
                        val y = if (spec.horizontal) {
                            val totalH = rowNodes.size * nh + (rowNodes.size - 1) * 18.dp.toPx()
                            val startY = ((size.height - totalH) / 2f).coerceAtLeast(10.dp.toPx())
                            startY + laneIdx * (nh + 18.dp.toPx())
                        } else {
                            10.dp.toPx() + lvl * (nh + gy)
                        }
                        rects[node.id] = Offset(x, y) to Size(nw, nh)
                    }
                }

                // Draw directed edges
                val dashEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 6f))
                spec.edges.forEach { edge ->
                    val from = rects[edge.fromId] ?: return@forEach
                    val to = rects[edge.toId] ?: return@forEach
                    val p1 = if (spec.horizontal) Offset(from.first.x + from.second.width, from.first.y + from.second.height / 2f)
                    else Offset(from.first.x + from.second.width / 2f, from.first.y + from.second.height)
                    val p2 = if (spec.horizontal) Offset(to.first.x, to.first.y + to.second.height / 2f)
                    else Offset(to.first.x + to.second.width / 2f, to.first.y)
                    val endP = Offset(
                        p1.x + (p2.x - p1.x) * progress,
                        p1.y + (p2.y - p1.y) * progress,
                    )
                    drawLine(
                        color = edgeColor,
                        start = p1,
                        end = endP,
                        strokeWidth = 1.8.dp.toPx(),
                        pathEffect = if (edge.dashed) dashEffect else null,
                    )
                    if (progress > 0.7f) {
                        val angle = atan2((p2.y - p1.y).toDouble(), (p2.x - p1.x).toDouble())
                        val headLen = 7.dp.toPx()
                        val a1 = Offset((endP.x - headLen * cos(angle - 0.45)).toFloat(), (endP.y - headLen * sin(angle - 0.45)).toFloat())
                        val a2 = Offset((endP.x - headLen * cos(angle + 0.45)).toFloat(), (endP.y - headLen * sin(angle + 0.45)).toFloat())
                        drawLine(edgeColor, endP, a1, strokeWidth = 1.8.dp.toPx())
                        drawLine(edgeColor, endP, a2, strokeWidth = 1.8.dp.toPx())
                    }
                    edge.label?.takeIf { progress > 0.5f }?.let { lbl ->
                        val m = textMeasurer.measure(lbl, style = labelStyle.copy(fontSize = 9.sp))
                        val mid = Offset((p1.x + p2.x) / 2f - m.size.width / 2f, (p1.y + p2.y) / 2f - m.size.height / 2f)
                        drawRoundRect(
                            color = badgeBg,
                            topLeft = Offset(mid.x - 3.dp.toPx(), mid.y - 1.dp.toPx()),
                            size = Size(m.size.width + 6.dp.toPx(), m.size.height + 2.dp.toPx()),
                            cornerRadius = CornerRadius(4.dp.toPx(), 4.dp.toPx()),
                        )
                        drawText(m, color = edgeColor, topLeft = mid)
                    }
                }

                // Draw nodes
                val innerMaxPx = (nw - 14.dp.toPx()).toInt().coerceAtLeast(24)
                spec.nodes.forEach { node ->
                    val (pos, sz) = rects[node.id] ?: return@forEach
                    val scaledFill = nodeFill.copy(alpha = nodeFill.alpha * progress)
                    when (node.shape) {
                        RichVisualSpec.NodeShape.DIAMOND -> {
                            val cx = pos.x + sz.width / 2f
                            val cy = pos.y + sz.height / 2f
                            val path = Path().apply {
                                moveTo(cx, pos.y)
                                lineTo(pos.x + sz.width, cy)
                                lineTo(cx, pos.y + sz.height)
                                lineTo(pos.x, cy)
                                close()
                            }
                            drawPath(path, color = scaledFill)
                            drawPath(path, color = primary.copy(alpha = progress), style = Stroke(1.4.dp.toPx()))
                        }
                        RichVisualSpec.NodeShape.CIRCLE -> {
                            val cr = CornerRadius(sz.height / 2f, sz.height / 2f)
                            drawRoundRect(scaledFill, pos, sz, cornerRadius = cr)
                            drawRoundRect(primary.copy(alpha = progress), pos, sz, cornerRadius = cr, style = Stroke(1.4.dp.toPx()))
                        }
                        RichVisualSpec.NodeShape.RECT -> {
                            val cr = CornerRadius(6.dp.toPx(), 6.dp.toPx())
                            drawRoundRect(scaledFill, pos, sz, cornerRadius = cr)
                            drawRoundRect(primary.copy(alpha = progress), pos, sz, cornerRadius = cr, style = Stroke(1.4.dp.toPx()))
                        }
                        RichVisualSpec.NodeShape.ROUNDED -> {
                            val cr = CornerRadius(14.dp.toPx(), 14.dp.toPx())
                            drawRoundRect(scaledFill, pos, sz, cornerRadius = cr)
                            drawRoundRect(primary.copy(alpha = progress), pos, sz, cornerRadius = cr, style = Stroke(1.4.dp.toPx()))
                        }
                    }
                    val m = textMeasurer.measure(
                        text = node.label.take(28),
                        style = labelStyle.copy(fontSize = if (nw < 110.dp.toPx()) 10.sp else 11.sp),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        constraints = androidx.compose.ui.unit.Constraints(maxWidth = innerMaxPx),
                    )
                    drawText(
                        m,
                        color = textColor.copy(alpha = progress),
                        topLeft = Offset(pos.x + (sz.width - m.size.width) / 2f, pos.y + (sz.height - m.size.height) / 2f),
                    )
                }
            }
        }
    }
}

@Composable
private fun SequenceDiagramCanvas(spec: RichVisualSpec.Sequence, progress: Float) {
    val textMeasurer = rememberTextMeasurer()
    val primary = MaterialTheme.colorScheme.primary
    val boxColor = MaterialTheme.colorScheme.primaryContainer
    val textColor = MaterialTheme.colorScheme.onPrimaryContainer
    val lineColor = MaterialTheme.colorScheme.onSurfaceVariant
    val labelStyle = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp)

    val count = spec.participants.size.coerceAtLeast(1)
    val canvasW = maxOf(280, count * 116).dp
    val canvasH = (64 + spec.messages.size * 42).dp

    Box(modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
        Canvas(modifier = Modifier.width(canvasW).height(canvasH)) {
            val colW = size.width / count
            val xCenters = spec.participants.mapIndexed { i, _ -> colW * (i + 0.5f) }
            val boxW = 92.dp.toPx()
            val boxH = 28.dp.toPx()

            // Lifelines + headers
            spec.participants.forEachIndexed { idx, name ->
                val cx = xCenters[idx]
                drawLine(
                    color = lineColor.copy(alpha = 0.45f),
                    start = Offset(cx, boxH + 8.dp.toPx()),
                    end = Offset(cx, size.height - 8.dp.toPx()),
                    strokeWidth = 1.2.dp.toPx(),
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 6f)),
                )
                drawRoundRect(
                    color = boxColor,
                    topLeft = Offset(cx - boxW / 2f, 6.dp.toPx()),
                    size = Size(boxW, boxH),
                    cornerRadius = CornerRadius(8.dp.toPx(), 8.dp.toPx()),
                )
                val m = textMeasurer.measure(name.take(12), style = labelStyle.copy(fontWeight = FontWeight.SemiBold))
                drawText(m, color = textColor, topLeft = Offset(cx - m.size.width / 2f, 6.dp.toPx() + (boxH - m.size.height) / 2f))
            }

            // Messages
            val dash = PathEffect.dashPathEffect(floatArrayOf(8f, 6f))
            spec.messages.forEachIndexed { idx, msg ->
                val fIdx = spec.participants.indexOf(msg.from).coerceAtLeast(0)
                val tIdx = spec.participants.indexOf(msg.to).coerceAtLeast(0)
                val x1 = xCenters[fIdx]
                val x2 = xCenters[tIdx]
                val y = boxH + 34.dp.toPx() + idx * 40.dp.toPx()
                val curX2 = x1 + (x2 - x1) * progress
                drawLine(
                    color = primary,
                    start = Offset(x1, y),
                    end = Offset(curX2, y),
                    strokeWidth = 1.8.dp.toPx(),
                    pathEffect = if (msg.dashed) dash else null,
                )
                if (progress > 0.7f && abs(x2 - x1) > 4f) {
                    val dir = if (x2 >= x1) 1f else -1f
                    drawLine(primary, Offset(curX2, y), Offset(curX2 - dir * 7.dp.toPx(), y - 4.dp.toPx()), strokeWidth = 1.8.dp.toPx())
                    drawLine(primary, Offset(curX2, y), Offset(curX2 - dir * 7.dp.toPx(), y + 4.dp.toPx()), strokeWidth = 1.8.dp.toPx())
                }
                val m = textMeasurer.measure(msg.text.take(36), style = labelStyle)
                val midX = (x1 + x2) / 2f - m.size.width / 2f
                drawText(m, color = lineColor, topLeft = Offset(midX.coerceIn(4f, size.width - m.size.width - 4f), y - m.size.height - 3.dp.toPx()))
            }
        }
    }
}

private fun formatCompactNumber(v: Double): String {
    val clean = if (abs(v) < 1e-9) 0.0 else v
    val absV = abs(clean)
    return when {
        absV >= 1_000_000 -> String.format(Locale.US, "%.1fM", clean / 1_000_000.0)
        absV >= 1_000 -> String.format(Locale.US, "%.1fk", clean / 1_000.0)
        abs(clean - clean.roundToLong()) < 1e-6 -> clean.roundToLong().toString()
        else -> String.format(Locale.US, "%.2f", clean).trimEnd('0').trimEnd('.')
    }
}
