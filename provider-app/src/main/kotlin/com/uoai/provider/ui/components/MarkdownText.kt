package com.uoai.provider.ui.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.WrapText
import androidx.compose.material.icons.rounded.BarChart
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckBox
import androidx.compose.material.icons.rounded.CheckBoxOutlineBlank
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Lightbulb
import androidx.compose.material.icons.rounded.TableChart
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import java.util.Locale

internal enum class TableAlign { LEFT, CENTER, RIGHT }
internal enum class CalloutKind { NOTE, TIP, IMPORTANT, WARNING, CAUTION }

internal sealed interface MdBlock {
    data class Heading(val level: Int, val text: String) : MdBlock
    data class Paragraph(val text: String) : MdBlock
    data class BulletItem(val marker: String, val text: String, val indent: Int = 0) : MdBlock
    data class TaskItem(val checked: Boolean, val text: String, val indent: Int = 0) : MdBlock
    data class CodeBlock(val language: String?, val code: String, val closed: Boolean = true) : MdBlock
    data class MathBlock(val latex: String) : MdBlock
    data class BlockQuote(val text: String) : MdBlock
    data class Callout(val kind: CalloutKind, val title: String, val body: String) : MdBlock
    data class Table(
        val headers: List<String>,
        val alignments: List<TableAlign>,
        val rows: List<List<String>>,
    ) : MdBlock
    data class VisualBlock(val language: String, val rawSource: String, val spec: RichVisualSpec) : MdBlock
    data object Rule : MdBlock
}

/**
 * Rich, streaming-safe Jetpack Compose response renderer supporting standard Markdown,
 * stacked LaTeX block & inline math, interactive tables with numeric chart toggling,
 * animated Canvas graphs/function plots/Mermaid flowcharts & sequence diagrams, syntax-highlighted
 * code blocks, GitHub-style callouts, task checklists, and smooth streaming pulse indicators.
 */
@Composable
fun MarkdownText(
    markdown: String,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.onSurface,
    isStreaming: Boolean = false,
) {
    val blocks = remember(markdown) { parseMarkdownBlocks(markdown) }
    val codeBg = MaterialTheme.colorScheme.surfaceVariant
    val primaryColor = MaterialTheme.colorScheme.primary
    val highlightBg = primaryColor.copy(alpha = 0.16f)
    val mutedColor = MaterialTheme.colorScheme.onSurfaceVariant
    val isDark = isSystemInDarkTheme()

    val cursorAlpha = if (isStreaming) {
        val transition = rememberInfiniteTransition(label = "stream_cursor")
        val alpha by transition.animateFloat(
            initialValue = 1f,
            targetValue = 0.18f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 520, easing = LinearEasing),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "cursor_alpha",
        )
        alpha
    } else {
        0f
    }

    SelectionContainer(modifier = modifier) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            blocks.forEachIndexed { idx, block ->
                val isTail = isStreaming && idx == blocks.lastIndex
                key(idx) {
                    when (block) {
                        is MdBlock.Heading -> {
                            val style = when (block.level) {
                                1 -> MaterialTheme.typography.titleLarge
                                2 -> MaterialTheme.typography.titleMedium
                                else -> MaterialTheme.typography.titleSmall
                            }
                            val annotated = remember(block.text, codeBg, primaryColor, highlightBg) {
                                parseInlineMarkdown(block.text, codeBg, primaryColor, highlightBg)
                            }
                            Text(
                                text = if (isTail) appendLiveCursor(annotated, primaryColor, cursorAlpha) else annotated,
                                style = style.copy(fontWeight = FontWeight.SemiBold),
                                color = color,
                                modifier = Modifier.padding(top = if (block.level <= 2) 4.dp else 2.dp),
                            )
                        }
                        is MdBlock.Paragraph -> {
                            val annotated = remember(block.text, codeBg, primaryColor, highlightBg) {
                                parseInlineMarkdown(block.text, codeBg, primaryColor, highlightBg)
                            }
                            Text(
                                text = if (isTail) appendLiveCursor(annotated, primaryColor, cursorAlpha) else annotated,
                                style = MaterialTheme.typography.bodyMedium,
                                color = color,
                            )
                        }
                        is MdBlock.BulletItem -> {
                            val annotated = remember(block.text, codeBg, primaryColor, highlightBg) {
                                parseInlineMarkdown(block.text, codeBg, primaryColor, highlightBg)
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = (block.indent * 12).dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = block.marker,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = primaryColor,
                                )
                                Text(
                                    text = if (isTail) appendLiveCursor(annotated, primaryColor, cursorAlpha) else annotated,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = color,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                        is MdBlock.TaskItem -> {
                            val annotated = remember(block.text, codeBg, primaryColor, highlightBg) {
                                parseInlineMarkdown(block.text, codeBg, primaryColor, highlightBg)
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = (block.indent * 12).dp),
                                verticalAlignment = Alignment.Top,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Icon(
                                    imageVector = if (block.checked) Icons.Rounded.CheckBox else Icons.Rounded.CheckBoxOutlineBlank,
                                    contentDescription = if (block.checked) "Completed" else "Pending",
                                    tint = if (block.checked) primaryColor else mutedColor,
                                    modifier = Modifier.padding(top = 2.dp).size(18.dp),
                                )
                                Text(
                                    text = if (isTail) appendLiveCursor(annotated, primaryColor, cursorAlpha) else annotated,
                                    style = MaterialTheme.typography.bodyMedium.copy(
                                        textDecoration = if (block.checked) TextDecoration.LineThrough else TextDecoration.None,
                                    ),
                                    color = if (block.checked) mutedColor else color,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                        is MdBlock.BlockQuote -> {
                            val annotated = remember(block.text, codeBg, primaryColor, highlightBg) {
                                parseInlineMarkdown(block.text, codeBg, primaryColor, highlightBg)
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(IntrinsicSize.Min),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .width(3.dp)
                                        .fillMaxHeight()
                                        .background(primaryColor.copy(alpha = 0.65f), RoundedCornerShape(2.dp)),
                                )
                                Spacer(Modifier.width(10.dp))
                                Text(
                                    text = if (isTail) appendLiveCursor(annotated, primaryColor, cursorAlpha) else annotated,
                                    style = MaterialTheme.typography.bodyMedium.copy(fontStyle = FontStyle.Italic),
                                    color = mutedColor,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                        is MdBlock.Callout -> {
                            val bodyAnnotated = remember(block.body, codeBg, primaryColor, highlightBg) {
                                parseInlineMarkdown(block.body, codeBg, primaryColor, highlightBg)
                            }
                            CalloutCard(
                                kind = block.kind,
                                title = block.title,
                                body = if (isTail) appendLiveCursor(bodyAnnotated, primaryColor, cursorAlpha) else bodyAnnotated,
                                textColor = color,
                            )
                        }
                        is MdBlock.MathBlock -> {
                            MathBlockCard(
                                latex = block.latex,
                                textColor = color,
                            )
                        }
                        is MdBlock.VisualBlock -> {
                            val kindLabel = when (block.spec) {
                                is RichVisualSpec.FunctionPlot -> "Function Plot"
                                is RichVisualSpec.Flowchart -> "Flowchart"
                                is RichVisualSpec.Sequence -> "Sequence Diagram"
                                is RichVisualSpec.Chart -> "${block.spec.kind.name.lowercase().replaceFirstChar { it.uppercase() }} Chart"
                            }
                            RichVisualCard(
                                spec = block.spec,
                                rawSource = block.rawSource,
                                kindLabel = kindLabel,
                            )
                        }
                        is MdBlock.Table -> {
                            RichMarkdownTable(
                                table = block,
                                textColor = color,
                                codeBg = codeBg,
                                primaryColor = primaryColor,
                                highlightBg = highlightBg,
                            )
                        }
                        is MdBlock.CodeBlock -> {
                            CodeBlockCard(
                                code = block.code,
                                language = block.language,
                                isDark = isDark,
                                textColor = color,
                                primaryColor = primaryColor,
                                mutedColor = mutedColor,
                                isStreamingTail = isTail,
                            )
                        }
                        MdBlock.Rule -> {
                            HorizontalDivider(
                                color = MaterialTheme.colorScheme.outlineVariant,
                                modifier = Modifier.padding(vertical = 2.dp),
                            )
                        }
                    }
                }
            }
            if (isStreaming && blocks.lastOrNull() !is MdBlock.Heading &&
                blocks.lastOrNull() !is MdBlock.Paragraph &&
                blocks.lastOrNull() !is MdBlock.BulletItem &&
                blocks.lastOrNull() !is MdBlock.TaskItem &&
                blocks.lastOrNull() !is MdBlock.BlockQuote &&
                blocks.lastOrNull() !is MdBlock.Callout
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(width = 8.dp, height = 14.dp)
                            .alpha(cursorAlpha)
                            .background(primaryColor, RoundedCornerShape(2.dp)),
                    )
                }
            }
        }
    }
}

/** Smooth 3-dot thinking wave displayed while waiting for first streamed token. */
@Composable
fun ThinkingDotsIndicator(
    label: String = "Thinking",
    modifier: Modifier = Modifier,
) {
    val transition = rememberInfiniteTransition(label = "thinking_dots")
    val phase by transition.animateFloat(
        initialValue = 0f,
        targetValue = 3f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 900, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "dot_phase",
    )
    Row(
        modifier = modifier.padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
            for (i in 0..2) {
                val dist = kotlin.math.abs(((phase - i + 3f) % 3f) - 1f).coerceIn(0f, 1f)
                val alpha = 0.25f + (1f - dist) * 0.75f
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .alpha(alpha)
                        .background(MaterialTheme.colorScheme.primary, CircleShape),
                )
            }
        }
    }
}

private fun appendLiveCursor(base: AnnotatedString, cursorColor: Color, alpha: Float): AnnotatedString =
    buildAnnotatedString {
        append(base)
        pushStyle(SpanStyle(color = cursorColor.copy(alpha = alpha), fontWeight = FontWeight.Bold))
        append(" ▍")
        pop()
    }

@Composable
private fun CalloutCard(
    kind: CalloutKind,
    title: String,
    body: AnnotatedString,
    textColor: Color,
) {
    val accent = when (kind) {
        CalloutKind.NOTE -> MaterialTheme.colorScheme.primary
        CalloutKind.TIP -> Color(0xFF10B981)
        CalloutKind.IMPORTANT -> Color(0xFF8B5CF6)
        CalloutKind.WARNING -> Color(0xFFF59E0B)
        CalloutKind.CAUTION -> MaterialTheme.colorScheme.error
    }
    val icon = when (kind) {
        CalloutKind.NOTE -> Icons.Rounded.Info
        CalloutKind.TIP -> Icons.Rounded.Lightbulb
        CalloutKind.IMPORTANT -> Icons.Rounded.Info
        CalloutKind.WARNING -> Icons.Rounded.WarningAmber
        CalloutKind.CAUTION -> Icons.Rounded.ErrorOutline
    }
    Surface(
        color = accent.copy(alpha = 0.08f),
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, accent.copy(alpha = 0.35f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
            Box(modifier = Modifier.width(4.dp).fillMaxHeight().background(accent))
            Column(
                modifier = Modifier.weight(1f).padding(horizontal = 12.dp, vertical = 9.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Icon(icon, null, tint = accent, modifier = Modifier.size(16.dp))
                    Text(title, style = MaterialTheme.typography.labelLarge, color = accent, fontWeight = FontWeight.SemiBold)
                }
                Text(body, style = MaterialTheme.typography.bodyMedium, color = textColor)
            }
        }
    }
}

@Composable
private fun RichMarkdownTable(
    table: MdBlock.Table,
    textColor: Color,
    codeBg: Color,
    primaryColor: Color,
    highlightBg: Color,
) {
    val chartSpec = remember(table) { RichVisualParser.fromNumericTable(table.headers, table.rows) }
    var showChart by remember(table) { mutableStateOf(false) }

    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth().animateContentSize(),
    ) {
        Column {
            if (chartSpec != null) {
                DisableSelection {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "${table.rows.size} rows · ${table.headers.size} columns",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Surface(
                            color = if (showChart) primaryColor.copy(alpha = 0.14f) else MaterialTheme.colorScheme.surfaceContainerHigh,
                            shape = RoundedCornerShape(999.dp),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .clickable { showChart = !showChart },
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                Icon(
                                    imageVector = if (showChart) Icons.Rounded.TableChart else Icons.Rounded.BarChart,
                                    contentDescription = null,
                                    tint = primaryColor,
                                    modifier = Modifier.size(14.dp),
                                )
                                Text(
                                    text = if (showChart) "Show Table" else "View Chart",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = primaryColor,
                                    fontWeight = FontWeight.Medium,
                                )
                            }
                        }
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                }
            }

            if (showChart && chartSpec != null) {
                DisableSelection {
                    Box(modifier = Modifier.fillMaxWidth().padding(12.dp)) {
                        ChartCanvas(spec = chartSpec, progress = 1f)
                    }
                }
            } else {
                val colCount = table.headers.size.coerceAtLeast(1)
                val baseColWidth = when {
                    colCount <= 2 -> 140.dp
                    colCount == 3 -> 116.dp
                    else -> 104.dp
                }
                BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                    val availableWidth = maxWidth
                    val stretchedWidth = availableWidth / colCount
                    val colWidth = if (baseColWidth * colCount < availableWidth) stretchedWidth else baseColWidth
                    val maxColWidth = maxOf(240.dp, colWidth)
                    Box(modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                        Column(modifier = Modifier.widthIn(min = availableWidth).width(IntrinsicSize.Max)) {
                            // Header Row
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                            ) {
                                table.headers.forEachIndexed { cIdx, h ->
                                    val align = when (table.alignments.getOrElse(cIdx) { TableAlign.LEFT }) {
                                        TableAlign.CENTER -> TextAlign.Center
                                        TableAlign.RIGHT -> TextAlign.End
                                        TableAlign.LEFT -> TextAlign.Start
                                    }
                                    val parsed = remember(h, codeBg, primaryColor, highlightBg) {
                                        parseInlineMarkdown(h, codeBg, primaryColor, highlightBg)
                                    }
                                    Text(
                                        text = parsed,
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        color = textColor,
                                        textAlign = align,
                                        modifier = Modifier.widthIn(min = colWidth, max = maxColWidth).padding(horizontal = 10.dp, vertical = 8.dp),
                                    )
                                }
                            }
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                            // Body Rows
                            table.rows.forEachIndexed { rIdx, row ->
                                val rowBg = if (rIdx % 2 == 1) MaterialTheme.colorScheme.surfaceContainerLow else Color.Transparent
                                Row(modifier = Modifier.fillMaxWidth().background(rowBg)) {
                                    for (cIdx in 0 until colCount) {
                                        val cell = row.getOrElse(cIdx) { "" }
                                        val align = when (table.alignments.getOrElse(cIdx) { TableAlign.LEFT }) {
                                            TableAlign.CENTER -> TextAlign.Center
                                            TableAlign.RIGHT -> TextAlign.End
                                            TableAlign.LEFT -> TextAlign.Start
                                        }
                                        val parsed = remember(cell, codeBg, primaryColor, highlightBg) {
                                            parseInlineMarkdown(cell, codeBg, primaryColor, highlightBg)
                                        }
                                        Text(
                                            text = parsed,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = textColor,
                                            textAlign = align,
                                            modifier = Modifier.widthIn(min = colWidth, max = maxColWidth).padding(horizontal = 10.dp, vertical = 7.dp),
                                        )
                                    }
                                }
                                if (rIdx < table.rows.lastIndex) {
                                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CodeBlockCard(
    code: String,
    language: String?,
    isDark: Boolean,
    textColor: Color,
    primaryColor: Color,
    mutedColor: Color,
    isStreamingTail: Boolean,
) {
    val highlighted = remember(code, language, isDark) {
        highlightSyntax(code, language, isDark)
    }
    @Suppress("DEPRECATION")
    val clipboard = LocalClipboardManager.current
    var copied by remember(code) { mutableStateOf(false) }
    var wrapLines by remember { mutableStateOf(false) }

    LaunchedEffect(copied) {
        if (copied) {
            delay(1500L)
            copied = false
        }
    }

    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column {
            DisableSelection {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val lineCount = remember(code) { if (code.isEmpty()) 0 else code.count { it == '\n' } + 1 }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = language ?: "code",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = primaryColor,
                        )
                        if (lineCount > 0) {
                            Text(
                                text = "$lineCount lines" + if (isStreamingTail) " · streaming" else "",
                                style = MaterialTheme.typography.labelSmall,
                                color = mutedColor,
                            )
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(
                            onClick = { wrapLines = !wrapLines },
                            modifier = Modifier.size(28.dp),
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.WrapText,
                                contentDescription = if (wrapLines) "Unwrap lines" else "Wrap lines",
                                modifier = Modifier.size(15.dp),
                                tint = if (wrapLines) primaryColor else mutedColor,
                            )
                        }
                        IconButton(
                            onClick = {
                                clipboard.setText(AnnotatedString(code))
                                copied = true
                            },
                            modifier = Modifier.size(28.dp),
                        ) {
                            AnimatedContent(targetState = copied, label = "copy_icon") { isCopied ->
                                Icon(
                                    imageVector = if (isCopied) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                                    contentDescription = if (isCopied) "Copied code" else "Copy code",
                                    modifier = Modifier.size(15.dp),
                                    tint = if (isCopied) primaryColor else mutedColor,
                                )
                            }
                        }
                    }
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Text(
                text = highlighted,
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                color = textColor,
                modifier = if (wrapLines) {
                    Modifier.fillMaxWidth().padding(12.dp)
                } else {
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(12.dp)
                },
            )
        }
    }
}

private val HEADING_REGEX = Regex("""^(#{1,6})\s+(.+)$""")
private val ORDERED_REGEX = Regex("""^(\s*)(\d+\.)\s+(.+)$""")
private val TASK_REGEX = Regex("""^(\s*)[-*•]\s+\[([ xX])\]\s+(.+)$""")
private val UNORDERED_REGEX = Regex("""^(\s*)[-*•]\s+(.+)$""")
private val RULE_REGEX = Regex("""^\s*([-*_])\1{2,}\s*$""")
private val TABLE_SEP_REGEX = Regex("""^\s*\|?(?:\s*:?-{2,}:?\s*\|)+\s*:?-{2,}:?\s*\|?\s*$""")
private val CALLOUT_REGEX = Regex("""^\[!(NOTE|TIP|IMPORTANT|WARNING|CAUTION)]\s*(.*)$""", RegexOption.IGNORE_CASE)

internal fun parseMarkdownBlocks(input: String): List<MdBlock> {
    if (input.isBlank()) return emptyList()
    val lines = input.replace("\r\n", "\n").split("\n")
    val out = mutableListOf<MdBlock>()
    val paragraph = StringBuilder()

    fun flushParagraph() {
        val text = paragraph.toString().trim()
        if (text.isNotEmpty()) out += MdBlock.Paragraph(text)
        paragraph.clear()
    }

    var i = 0
    while (i < lines.size) {
        val line = lines[i]
        val trimmed = line.trim()

        // Fenced block (`code`, `chart`, `plot`, `graph`, `mermaid`, `latex`/`math`)
        if (trimmed.startsWith("```")) {
            flushParagraph()
            val lang = trimmed.removePrefix("```").trim().takeIf { it.isNotEmpty() }
            val codeBuf = StringBuilder()
            i++
            var closed = false
            while (i < lines.size) {
                if (lines[i].trim().startsWith("```")) {
                    closed = true
                    break
                }
                if (codeBuf.isNotEmpty()) codeBuf.append('\n')
                codeBuf.append(lines[i])
                i++
            }
            val body = codeBuf.toString()
            val langLower = lang?.lowercase(Locale.US)
            when {
                langLower in setOf("latex", "math", "tex") && body.isNotBlank() -> {
                    out += MdBlock.MathBlock(body)
                }
                RichVisualParser.isVisualFence(lang) && closed -> {
                    val visual = RichVisualParser.parse(lang, body)
                    if (visual != null) {
                        out += MdBlock.VisualBlock(lang!!, body, visual)
                    } else {
                        out += MdBlock.CodeBlock(lang, body, closed = closed)
                    }
                }
                else -> {
                    out += MdBlock.CodeBlock(lang, body, closed = closed)
                }
            }
            if (closed) i++
            continue
        }

        // Display Math Block: `$$ ... $$` or `\[ ... \]`
        if (trimmed.startsWith("$$") || trimmed.startsWith("\\[")) {
            flushParagraph()
            val closeDelim = if (trimmed.startsWith("$$")) "$$" else "\\]"
            val openLen = 2
            val restFirst = trimmed.drop(openLen)
            val sameLineClose = restFirst.indexOf(closeDelim)
            if (sameLineClose >= 0) {
                val latex = restFirst.substring(0, sameLineClose).trim()
                if (latex.isNotEmpty()) out += MdBlock.MathBlock(latex)
                val trailing = restFirst.substring(sameLineClose + closeDelim.length).trim()
                if (trailing.isNotEmpty()) paragraph.append(trailing)
                i++
                continue
            } else {
                val mathBuf = StringBuilder(restFirst)
                i++
                var closed = false
                while (i < lines.size) {
                    val cur = lines[i].trim()
                    val endIdx = cur.indexOf(closeDelim)
                    if (endIdx >= 0) {
                        if (endIdx > 0) {
                            if (mathBuf.isNotEmpty()) mathBuf.append('\n')
                            mathBuf.append(cur.substring(0, endIdx))
                        }
                        closed = true
                        break
                    }
                    if (mathBuf.isNotEmpty()) mathBuf.append('\n')
                    mathBuf.append(lines[i])
                    i++
                }
                val latex = mathBuf.toString().trim()
                if (latex.isNotEmpty()) out += MdBlock.MathBlock(latex)
                if (closed) i++
                continue
            }
        }

        // GFM Table
        if (trimmed.contains('|') && i + 1 < lines.size && TABLE_SEP_REGEX.matches(lines[i + 1].trim())) {
            flushParagraph()
            val headers = splitTableRow(trimmed)
            val sepCells = splitTableRow(lines[i + 1].trim())
            val alignments = headers.indices.map { idx ->
                val spec = sepCells.getOrElse(idx) { "" }.trim()
                when {
                    spec.startsWith(":") && spec.endsWith(":") -> TableAlign.CENTER
                    spec.endsWith(":") -> TableAlign.RIGHT
                    else -> TableAlign.LEFT
                }
            }
            i += 2
            val rows = mutableListOf<List<String>>()
            while (i < lines.size) {
                val rTrim = lines[i].trim()
                if (rTrim.isEmpty() || !rTrim.contains('|')) break
                rows += splitTableRow(rTrim)
                i++
            }
            out += MdBlock.Table(headers, alignments, rows)
            continue
        }

        if (trimmed.isEmpty()) {
            flushParagraph()
            i++
            continue
        }

        if (RULE_REGEX.matches(trimmed)) {
            flushParagraph()
            out += MdBlock.Rule
            i++
            continue
        }

        val heading = HEADING_REGEX.matchEntire(trimmed)
        if (heading != null) {
            flushParagraph()
            out += MdBlock.Heading(heading.groupValues[1].length, heading.groupValues[2].trim())
            i++
            continue
        }

        if (trimmed.startsWith(">")) {
            flushParagraph()
            val quoteLines = mutableListOf<String>()
            while (i < lines.size && lines[i].trim().startsWith(">")) {
                quoteLines += lines[i].trim().removePrefix(">").trimStart()
                i++
            }
            val firstLine = quoteLines.firstOrNull().orEmpty()
            val calloutMatch = CALLOUT_REGEX.matchEntire(firstLine.trim())
            if (calloutMatch != null) {
                val kind = runCatching {
                    CalloutKind.valueOf(calloutMatch.groupValues[1].uppercase(Locale.US))
                }.getOrDefault(CalloutKind.NOTE)
                val defaultTitle = kind.name.lowercase(Locale.US).replaceFirstChar { it.uppercase() }
                val customTitle = calloutMatch.groupValues[2].trim().ifEmpty { defaultTitle }
                val body = quoteLines.drop(1).joinToString("\n").trim()
                out += MdBlock.Callout(kind, customTitle, body.ifEmpty { customTitle })
            } else {
                out += MdBlock.BlockQuote(quoteLines.joinToString("\n"))
            }
            continue
        }

        val task = TASK_REGEX.matchEntire(line)
        if (task != null) {
            flushParagraph()
            val indent = (task.groupValues[1].length / 2).coerceAtMost(3)
            val checked = task.groupValues[2].equals("x", ignoreCase = true)
            out += MdBlock.TaskItem(checked, task.groupValues[3].trim(), indent)
            i++
            continue
        }

        val ordered = ORDERED_REGEX.matchEntire(line)
        if (ordered != null) {
            flushParagraph()
            val indent = (ordered.groupValues[1].length / 2).coerceAtMost(3)
            out += MdBlock.BulletItem(ordered.groupValues[2], ordered.groupValues[3].trim(), indent)
            i++
            continue
        }

        val unordered = UNORDERED_REGEX.matchEntire(line)
        if (unordered != null) {
            flushParagraph()
            val indent = (unordered.groupValues[1].length / 2).coerceAtMost(3)
            out += MdBlock.BulletItem("•", unordered.groupValues[2].trim(), indent)
            i++
            continue
        }

        if (paragraph.isNotEmpty()) paragraph.append('\n')
        paragraph.append(trimmed)
        i++
    }
    flushParagraph()
    return out
}

private fun splitTableRow(raw: String): List<String> {
    var trimmed = raw.trim()
    if (trimmed.startsWith("|")) trimmed = trimmed.drop(1)
    if (trimmed.endsWith("|") && !trimmed.endsWith("\\|")) trimmed = trimmed.dropLast(1)
    val cells = mutableListOf<String>()
    val cur = StringBuilder()
    var i = 0
    while (i < trimmed.length) {
        if (trimmed[i] == '\\' && i + 1 < trimmed.length && trimmed[i + 1] == '|') {
            cur.append('|')
            i += 2
        } else if (trimmed[i] == '|') {
            cells += cur.toString().trim()
            cur.clear()
            i++
        } else {
            cur.append(trimmed[i])
            i++
        }
    }
    cells += cur.toString().trim()
    return cells
}

internal fun parseInlineMarkdown(
    text: String,
    codeBackground: Color,
    linkColor: Color,
    highlightBackground: Color = linkColor.copy(alpha = 0.16f),
): AnnotatedString = buildAnnotatedString {
    var i = 0
    val n = text.length
    while (i < n) {
        // Escaped punctuation e.g. `\$`
        if (text[i] == '\\' && i + 1 < n && text[i + 1] == '$') {
            append('$')
            i += 2
            continue
        }

        // Inline math `\( ... \)`
        if (text.startsWith("\\(", i)) {
            val end = text.indexOf("\\)", i + 2)
            if (end > i + 2) {
                val latex = text.substring(i + 2, end).trim()
                if (latex.isNotEmpty()) {
                    append(LatexParser.formatInline(latex))
                    i = end + 2
                    continue
                }
            }
        }

        // Inline math `$ ... $` (guarding against literal currency like `$50 and $60`)
        if (text[i] == '$' && (i + 1 >= n || text[i + 1] != '$')) {
            val end = findClosingInlineMathDollar(text, i + 1)
            if (end > i + 1) {
                val inner = text.substring(i + 1, end)
                if (looksLikeInlineMath(inner)) {
                    append(LatexParser.formatInline(inner))
                    i = end + 1
                    continue
                }
            }
        }

        // Inline code: `...`
        if (text[i] == '`') {
            val end = text.indexOf('`', i + 1)
            if (end > i + 1) {
                pushStyle(
                    SpanStyle(
                        fontFamily = FontFamily.Monospace,
                        background = codeBackground,
                    ),
                )
                append(text.substring(i + 1, end))
                pop()
                i = end + 1
                continue
            }
        }

        // Highlight: ==...==
        if (text.startsWith("==", i)) {
            val end = text.indexOf("==", i + 2)
            if (end > i + 2) {
                pushStyle(SpanStyle(background = highlightBackground))
                append(parseInlineMarkdown(text.substring(i + 2, end), codeBackground, linkColor, highlightBackground))
                pop()
                i = end + 2
                continue
            }
        }

        // Bold + Italic: ***...***
        if (text.startsWith("***", i)) {
            val end = text.indexOf("***", i + 3)
            if (end > i + 3) {
                pushStyle(SpanStyle(fontWeight = FontWeight.Bold, fontStyle = FontStyle.Italic))
                append(parseInlineMarkdown(text.substring(i + 3, end), codeBackground, linkColor, highlightBackground))
                pop()
                i = end + 3
                continue
            }
        }

        // Bold: **...** or __...__
        if (text.startsWith("**", i) || text.startsWith("__", i)) {
            val delim = text.substring(i, i + 2)
            val end = text.indexOf(delim, i + 2)
            if (end > i + 2) {
                pushStyle(SpanStyle(fontWeight = FontWeight.Bold))
                append(parseInlineMarkdown(text.substring(i + 2, end), codeBackground, linkColor, highlightBackground))
                pop()
                i = end + 2
                continue
            }
        }

        // Single Italic: *...*
        if (text[i] == '*' && i + 1 < n && !text[i + 1].isWhitespace()) {
            val end = text.indexOf('*', i + 1)
            if (end > i + 1 && !text[end - 1].isWhitespace()) {
                pushStyle(SpanStyle(fontStyle = FontStyle.Italic))
                append(parseInlineMarkdown(text.substring(i + 1, end), codeBackground, linkColor, highlightBackground))
                pop()
                i = end + 1
                continue
            }
        }

        // Strikethrough: ~~...~~
        if (text.startsWith("~~", i)) {
            val end = text.indexOf("~~", i + 2)
            if (end > i + 2) {
                pushStyle(SpanStyle(textDecoration = TextDecoration.LineThrough))
                append(parseInlineMarkdown(text.substring(i + 2, end), codeBackground, linkColor, highlightBackground))
                pop()
                i = end + 2
                continue
            }
        }

        // Markdown link: [label](url)
        if (text[i] == '[') {
            val closeBracket = text.indexOf(']', i + 1)
            if (closeBracket > i + 1 && closeBracket + 1 < n && text[closeBracket + 1] == '(') {
                val closeParen = text.indexOf(')', closeBracket + 2)
                if (closeParen > closeBracket + 2) {
                    pushStyle(SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline))
                    append(text.substring(i + 1, closeBracket))
                    pop()
                    i = closeParen + 1
                    continue
                }
            }
        }

        append(text[i])
        i++
    }
}

private fun findClosingInlineMathDollar(text: String, start: Int): Int {
    var i = start
    while (i < text.length) {
        if (text[i] == '\n') return -1
        if (text[i] == '\\') {
            i += 2
            continue
        }
        if (text[i] == '$') {
            if (i + 1 < text.length && text[i + 1] == '$') return -1
            return i
        }
        i++
    }
    return -1
}

internal fun looksLikeInlineMath(inner: String): Boolean {
    if (inner.isEmpty() || inner.first().isWhitespace() || inner.last().isWhitespace()) return false
    // Currency like `$100` followed later by `$200` has no math cues if inner starts with digits + words (`100 and`)
    val hasMathCue = inner.any { it in charArrayOf('\\', '^', '_', '=', '+', '*', '/', '(', ')', '{', '}', '<', '>', 'π', 'α', 'β', '∑', '∫') }
    if (hasMathCue) return true
    // Pure single variable `$x$` or short variable token `$n$`, not `$100` currency numbers
    return !inner.first().isDigit() && inner.length <= 24 && !inner.contains(' ')
}

private val CODE_KEYWORDS = setOf(
    "fun", "val", "var", "class", "interface", "object", "enum", "sealed", "data", "private",
    "public", "internal", "protected", "override", "suspend", "return", "if", "else", "when",
    "for", "while", "do", "try", "catch", "finally", "throw", "import", "package", "def", "async",
    "await", "lambda", "from", "as", "with", "yield", "const", "let", "function", "export",
    "default", "switch", "case", "break", "continue", "new", "true", "false", "null", "None",
    "True", "False", "SELECT", "FROM", "WHERE", "INSERT", "INTO", "VALUES", "CREATE", "TABLE",
    "JOIN", "ON", "AND", "OR", "ORDER", "BY", "LIMIT", "struct", "fn", "impl", "pub", "match",
    "mut", "use", "mod", "crate", "enum", "type", "extends", "implements", "static", "final",
    "void", "int", "long", "float", "double", "boolean", "elif", "pass", "raise", "in", "is",
)

private val CODE_TYPES = setOf(
    "String", "Int", "Long", "Float", "Double", "Boolean", "Unit", "Any", "Nothing",
    "List", "MutableList", "Map", "Set", "Flow", "StateFlow", "Job", "CoroutineScope",
    "Result", "Option", "Some", "Vec", "HashMap", "Array", "ByteArray", "FloatArray",
)

private val CODE_TOKEN_REGEX = Regex(
    """(//[^\n]*|/\*[\s\S]*?\*/|#[^\n]*|--[^\n]*|"(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*'|@[A-Za-z_][A-Za-z0-9_]*|\b\d+(?:\.\d+)?\b|\b[A-Za-z_][A-Za-z0-9_]*\b)""",
)

private fun highlightSyntax(code: String, language: String?, isDark: Boolean): AnnotatedString = buildAnnotatedString {
    val keywordColor = if (isDark) Color(0xFF7DD3FC) else Color(0xFF0369A1)
    val typeColor = if (isDark) Color(0xFFFDE68A) else Color(0xFF0F766E)
    val stringColor = if (isDark) Color(0xFF86EFAC) else Color(0xFF15803D)
    val commentColor = if (isDark) Color(0xFF94A3B8) else Color(0xFF64748B)
    val numberColor = if (isDark) Color(0xFFFDBA74) else Color(0xFFC2410C)
    val annotationColor = if (isDark) Color(0xFFC4B5FD) else Color(0xFF6D28D9)
    val isJson = language.equals("json", ignoreCase = true)

    var lastIndex = 0
    for (match in CODE_TOKEN_REGEX.findAll(code)) {
        if (match.range.first > lastIndex) {
            append(code.substring(lastIndex, match.range.first))
        }
        val token = match.value
        val style: SpanStyle? = when {
            token.startsWith("//") || token.startsWith("/*") || token.startsWith("--") ->
                SpanStyle(color = commentColor, fontStyle = FontStyle.Italic)
            token.startsWith("#") && !token.startsWith("#!") ->
                SpanStyle(color = commentColor, fontStyle = FontStyle.Italic)
            token.startsWith("\"") || token.startsWith("'") ->
                if (isJson && code.drop(match.range.last + 1).trimStart().startsWith(":")) {
                    SpanStyle(color = keywordColor, fontWeight = FontWeight.Medium)
                } else {
                    SpanStyle(color = stringColor)
                }
            token.startsWith("@") -> SpanStyle(color = annotationColor)
            token.first().isDigit() -> SpanStyle(color = numberColor)
            token in CODE_KEYWORDS -> SpanStyle(color = keywordColor, fontWeight = FontWeight.SemiBold)
            token in CODE_TYPES -> SpanStyle(color = typeColor)
            else -> null
        }
        if (style != null) {
            pushStyle(style)
            append(token)
            pop()
        } else {
            append(token)
        }
        lastIndex = match.range.last + 1
    }
    if (lastIndex < code.length) {
        append(code.substring(lastIndex))
    }
}
