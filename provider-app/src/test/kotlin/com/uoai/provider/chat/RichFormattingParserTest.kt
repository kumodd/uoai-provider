package com.uoai.provider.chat

import androidx.compose.ui.graphics.Color
import com.uoai.provider.presentation.markdownToSpeakableText
import com.uoai.provider.ui.components.CalloutKind
import com.uoai.provider.ui.components.ChartKind
import com.uoai.provider.ui.components.LatexParser
import com.uoai.provider.ui.components.MathExpressionEvaluator
import com.uoai.provider.ui.components.MathNode
import com.uoai.provider.ui.components.MdBlock
import com.uoai.provider.ui.components.RichVisualParser
import com.uoai.provider.ui.components.RichVisualSpec
import com.uoai.provider.ui.components.TableAlign
import com.uoai.provider.ui.components.looksLikeInlineMath
import com.uoai.provider.ui.components.parseInlineMarkdown
import com.uoai.provider.ui.components.parseMarkdownBlocks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI

class RichFormattingParserTest {

    @Test
    fun `parseMarkdownBlocks recognizes display math syntaxes and unclosed streaming math`() {
        val input = """
            # Calculus
            
            $$\int_0^1 x^2\,dx = \frac{1}{3}$$
            
            \[
            E = mc^2
            \]
            
            ```latex
            \sum_{k=1}^{n} k = \frac{n(n+1)}{2}
            ```
            
            ${'$'}${'$'}a^2 + b^2
        """.trimIndent()

        val blocks = parseMarkdownBlocks(input)
        assertTrue(blocks[0] is MdBlock.Heading)
        assertEquals(1, (blocks[0] as MdBlock.Heading).level)

        val mathBlocks = blocks.filterIsInstance<MdBlock.MathBlock>()
        assertEquals(4, mathBlocks.size)
        assertTrue(mathBlocks[0].latex.contains("""\int_0^1"""))
        assertTrue(mathBlocks[1].latex.contains("E = mc^2"))
        assertTrue(mathBlocks[2].latex.contains("""\sum_{k=1}^{n}"""))
        // Unclosed $$ at end of streaming token buffer still renders cleanly
        assertTrue(mathBlocks[3].latex.contains("a^2 + b^2"))
    }

    @Test
    fun `parseMarkdownBlocks handles callouts tasks aligned tables and rules`() {
        val input = """
            > [!WARNING]
            > Keep VRAM under 4 GB on mid-range phones.
            
            - [x] Quantized INT4 weights
            - [ ] Optional speculative decoding
              - Nested bullet
            
            | Model | Latency (ms) | Tokens/s |
            | :--- | :---: | ---: |
            | Gemma 4 E2B | 420 | 38.5 |
            | Qwen 2.5 | 510 | 29.0 |
            
            ---
        """.trimIndent()

        val blocks = parseMarkdownBlocks(input)
        val callout = blocks.filterIsInstance<MdBlock.Callout>().single()
        assertEquals(CalloutKind.WARNING, callout.kind)
        assertTrue(callout.body.contains("4 GB"))

        val tasks = blocks.filterIsInstance<MdBlock.TaskItem>()
        assertEquals(2, tasks.size)
        assertTrue(tasks[0].checked)
        assertFalse(tasks[1].checked)

        val bullets = blocks.filterIsInstance<MdBlock.BulletItem>()
        assertEquals(1, bullets.size)
        assertTrue(bullets[0].indent > 0)

        val table = blocks.filterIsInstance<MdBlock.Table>().single()
        assertEquals(listOf("Model", "Latency (ms)", "Tokens/s"), table.headers)
        assertEquals(listOf(TableAlign.LEFT, TableAlign.CENTER, TableAlign.RIGHT), table.alignments)
        assertEquals(2, table.rows.size)

        assertTrue(blocks.any { it is MdBlock.Rule })
    }

    @Test
    fun `inline math detection distinguishes formulas from currency amounts`() {
        assertFalse(looksLikeInlineMath("100"))
        assertFalse(looksLikeInlineMath("12.50 to "))
        assertTrue(looksLikeInlineMath("""x^2 + y^2"""))
        assertTrue(looksLikeInlineMath("""\alpha + \beta"""))
        assertTrue(looksLikeInlineMath("a_i"))

        val rendered = parseInlineMarkdown(
            text = """Price is $120 or $140, while $\alpha^2 + \beta$ and ==key term== plus \(x_0\).""",
            codeBackground = Color.DarkGray,
            linkColor = Color.Blue,
        ).text
        assertTrue("Currency preserved: $rendered", rendered.contains("$120"))
        assertTrue("Currency preserved: $rendered", rendered.contains("$140"))
        assertTrue("Greek symbols rendered: $rendered", rendered.contains("α") && rendered.contains("β"))
        assertTrue("Highlighted text kept: $rendered", rendered.contains("key term"))
        assertTrue("Inline \\(...\\) rendered: $rendered", rendered.contains("x"))
    }

    @Test
    fun `LatexParser builds structured AST for fractions radicals bigops and matrices`() {
        val quad = LatexParser.parse("""x = \frac{-b \pm \sqrt{b^2 - 4ac}}{2a}""")
        val nodes = (quad as? MathNode.Row)?.children ?: listOf(quad)
        val frac = nodes.filterIsInstance<MathNode.Fraction>().single()
        val numChildren = (frac.numerator as? MathNode.Row)?.children ?: listOf(frac.numerator)
        assertTrue(numChildren.any { it is MathNode.Sqrt })

        val sum = LatexParser.parse("""\sum_{i=1}^{n} i^2""")
        val sumNodes = (sum as? MathNode.Row)?.children ?: listOf(sum)
        val bigOp = sumNodes.filterIsInstance<MathNode.BigOp>().single()
        assertEquals("∑", bigOp.symbol)
        assertNotNull(bigOp.lower)
        assertNotNull(bigOp.upper)

        val matrix = LatexParser.parse("""\begin{pmatrix} 1 & 2 \\ 3 & 4 \end{pmatrix}""")
        val matNode = ((matrix as? MathNode.Row)?.children?.singleOrNull() ?: matrix) as MathNode.Matrix
        assertEquals(2, matNode.rows.size)
        assertEquals(2, matNode.rows[0].size)
        assertEquals("(", matNode.leftDelim)
        assertEquals(")", matNode.rightDelim)
    }

    @Test
    fun `RichVisualParser parses charts mermaid diagrams numeric tables and plots`() {
        val chartJson = """
            {
              "type": "line",
              "title": "Throughput",
              "labels": ["Q1", "Q2", "Q3"],
              "series": [
                {"name": "GPU", "values": [24.0, 31.5, 42.0]}
              ]
            }
        """.trimIndent()
        val lineChart = RichVisualParser.parse("chart", chartJson) as RichVisualSpec.Chart
        assertEquals(ChartKind.LINE, lineChart.kind)
        assertEquals("Throughput", lineChart.title)
        assertEquals(listOf("Q1", "Q2", "Q3"), lineChart.labels)
        assertEquals(3, lineChart.series.single().values.size)

        val kvChart = RichVisualParser.parse(
            "bar",
            """
                title: Memory Footprint (MB)
                Gemma 2B: 1650
                Whisper: 240
                Kokoro: 95
            """.trimIndent(),
        ) as RichVisualSpec.Chart
        assertEquals(ChartKind.BAR, kvChart.kind)
        assertEquals(3, kvChart.labels.size)
        assertEquals(1650.0, kvChart.series.single().values.first(), 0.01)

        val numericChart = RichVisualParser.fromNumericTable(
            headers = listOf("Backend", "Tokens/sec", "VRAM MB"),
            rows = listOf(listOf("CPU", "12.4", "900"), listOf("GPU", "38.2", "1800")),
        )
        assertNotNull(numericChart)
        assertEquals(2, numericChart!!.series.size)

        val nonNumeric = RichVisualParser.fromNumericTable(
            headers = listOf("City", "Country"),
            rows = listOf(listOf("Tokyo", "Japan")),
        )
        assertNull(nonNumeric)

        val flowchart = RichVisualParser.parse(
            "mermaid",
            """
                flowchart LR
                A[Audio Input] --> B{Model Ready?}
                B -->|Yes| C((Transcribe))
                B -.->|No| D(Download)
            """.trimIndent(),
        ) as RichVisualSpec.Flowchart
        assertTrue(flowchart.horizontal)
        assertEquals(4, flowchart.nodes.size)
        assertEquals(RichVisualSpec.NodeShape.DIAMOND, flowchart.nodes.first { it.id == "B" }.shape)
        assertEquals(RichVisualSpec.NodeShape.CIRCLE, flowchart.nodes.first { it.id == "C" }.shape)
        assertEquals(3, flowchart.edges.size)
        assertTrue(flowchart.edges.any { it.dashed && it.label == "No" })

        val sequence = RichVisualParser.parse(
            "mermaid",
            """
                sequenceDiagram
                User->>App: Ask Question
                App-->>LLM: Stream Tokens
            """.trimIndent(),
        ) as RichVisualSpec.Sequence
        assertEquals(listOf("User", "App", "LLM"), sequence.participants)
        assertEquals(2, sequence.messages.size)
        assertTrue(sequence.messages[1].dashed)

        val pie = RichVisualParser.parse(
            "mermaid",
            """
                pie title Device Split
                "Android" : 75
                "Desktop" : 25
            """.trimIndent(),
        ) as RichVisualSpec.Chart
        assertEquals(ChartKind.PIE, pie.kind)
        assertEquals(listOf("Android", "Desktop"), pie.labels)

        val plot = RichVisualParser.parse("plot", "title: Waves\nx: -3.14..3.14\ny = sin(x)") as RichVisualSpec.FunctionPlot
        assertEquals("Waves", plot.title)
        assertEquals(1, plot.equations.size)
        assertTrue(MathExpressionEvaluator.isValid("sin(x) + 0.5*x"))
        assertEquals(0.0, MathExpressionEvaluator.evaluate("sin(x)", 0.0), 1e-6)
        assertEquals(0.0, MathExpressionEvaluator.evaluate("cos(x)", PI / 2.0), 1e-6)
        assertEquals(13.0, MathExpressionEvaluator.evaluate("2x + 3", 5.0), 1e-6)
        assertEquals(4.0, MathExpressionEvaluator.evaluate("sqrt(16)", 0.0), 1e-6)

        assertNotNull(RichVisualParser.fromLatexEquation("""y = x^2"""))
        assertNotNull(RichVisualParser.fromLatexEquation("""y = \sin(x)"""))
        assertNotNull(RichVisualParser.fromLatexEquation("""f(x) = \frac{1}{x^2 + 1}"""))
        assertNull(RichVisualParser.fromLatexEquation("""y = mx + b"""))
        assertNull(RichVisualParser.fromLatexEquation("""E = mc^2"""))
        assertNull(RichVisualParser.fromLatexEquation("""y = x^2 = 4"""))
    }

    @Test
    fun `markdownToSpeakableText skips charts and reads math fractions cleanly`() {
        val raw = """
            > [!WARNING] Check battery level.
            Here is ==important== math: \frac{a}{b} and \sqrt{x}.
            ```chart
            A: 10
            B: 20
            ```
            ```kotlin
            println("hi")
            ```
        """.trimIndent()
        val spoken = markdownToSpeakableText(raw)
        assertTrue(spoken.contains("WARNING: Check battery level."))
        assertTrue(spoken.contains("important"))
        assertTrue(spoken.contains("a over b"))
        assertTrue(spoken.contains("square root of x"))
        assertTrue(spoken.contains("Chart or diagram omitted."))
        assertTrue(spoken.contains("Code snippet omitted."))
    }
}
