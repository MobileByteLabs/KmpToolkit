/*
 * Copyright 2026 MobileByteLabs · Apache 2.0
 */

package com.mobilebytelabs.kmptoolkit.pdfgenerator

import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.Base64
import kotlinx.coroutines.flow.MutableSharedFlow
import java.io.ByteArrayOutputStream
import android.graphics.pdf.PdfDocument as NativePdfDocument

/**
 * DSL → Android-native `PdfDocument`. Used when the document has no `Html` elements and is
 * simple enough to render via direct Canvas calls.
 *
 * Limitations (v0.1):
 *  - Text wrapping is naive (clip at width; no word-boundary)
 *  - Tables are rendered with fixed equal column widths
 *  - Images: only `ImageSource.Bytes` and `ImageSource.DataUri` supported synchronously
 *  - Headings use larger fixed sizes (1 → 14pt, 2 → 11pt, 3+ → 10pt)
 *
 * For pixel-perfect output use the HTML route (declare any `Html(raw)` element).
 */
internal class AndroidNativePdfRenderer(
    private val document: PdfDocument,
    private val options: PdfGeneratorOptions,
    private val progress: MutableSharedFlow<PdfProgressEvent>,
) {
    private val pdf = NativePdfDocument()
    private val paint =
        Paint().apply {
            isAntiAlias = true
            color = DEFAULT_COLOR
        }

    /** Table borders and dividers: a light hairline, never the text colour. */
    private val rule =
        Paint().apply {
            isAntiAlias = true
            color = RULE_COLOR
            style = Paint.Style.STROKE
            strokeWidth = RULE_WIDTH
        }

    /** Each element's own style: colour, size, weight, slant. Nothing carries over from the previous element. */
    private fun applyStyle(style: TextStyle) {
        paint.style = Paint.Style.FILL
        paint.textSize = style.size.toFloat()
        paint.isFakeBoldText = style.bold
        paint.textSkewX = if (style.italic) ITALIC_SKEW else 0f
        paint.color = style.colorHex?.let { runCatching { Color.parseColor(it) }.getOrNull() } ?: DEFAULT_COLOR
    }

    /** Where [text] starts so it sits LEFT / CENTER / RIGHT in the box from [left], [width] wide. */
    private fun alignedX(text: String, left: Float, width: Float, alignment: Alignment): Float = when (alignment) {
        Alignment.CENTER -> left + (width - paint.measureText(text)) / 2
        Alignment.RIGHT -> left + width - paint.measureText(text)
        else -> left
    }

    /** [text] cut to fit [width] with an ellipsis, in the current paint. */
    private fun fit(text: String, width: Float): String {
        if (paint.measureText(text) <= width) return text
        var end = text.length
        while (end > 0 && paint.measureText(text, 0, end) + paint.measureText(ELLIPSIS) > width) end--
        return text.take(end) + ELLIPSIS
    }

    fun render(): ByteArray {
        val widthMm = document.config.effectiveWidthMm
        val heightMm = document.config.effectiveHeightMm
        val widthPt = (widthMm * 2.834).toInt() // mm → points
        val heightPt = (heightMm * 2.834).toInt()
        val marginPt = (document.config.margins.top * 2.834).toInt()

        document.pages.forEachIndexed { pageIdx, page ->
            val pageInfo = NativePdfDocument.PageInfo.Builder(widthPt, heightPt, pageIdx + 1).create()
            val pdfPage = pdf.startPage(pageInfo)
            val canvas = pdfPage.canvas
            var y = marginPt.toFloat()
            val x = marginPt.toFloat()
            val maxWidth = widthPt - 2 * marginPt
            page.elements.forEach { el ->
                y = renderElement(canvas, el, x, y, maxWidth.toFloat())
            }
            pdf.finishPage(pdfPage)
            progress.tryEmit(PdfProgressEvent.PageRendered(pageIdx + 1, document.pages.size))
        }

        val out = ByteArrayOutputStream()
        pdf.writeTo(out)
        pdf.close()
        return out.toByteArray()
    }

    private fun renderElement(canvas: Canvas, el: PdfElement, x: Float, yIn: Float, maxWidth: Float): Float {
        var y = yIn
        when (el) {
            is PdfElement.Text -> {
                applyStyle(el.style)
                val line = fit(el.content, maxWidth)
                canvas.drawText(line, alignedX(line, x, maxWidth, el.style.alignment), y + el.style.size, paint)
                y += el.style.size * 1.4f
            }

            is PdfElement.Heading -> {
                val size =
                    when (el.level) {
                        1 -> 16
                        2 -> 13
                        3 -> 11
                        else -> 10
                    }
                applyStyle(TextStyle(bold = true, size = size))
                canvas.drawText(el.content, x, y + size, paint)
                paint.isFakeBoldText = false
                y += size * 1.6f
            }

            is PdfElement.Image -> {
                val bytes =
                    when (val src = el.source) {
                        is ImageSource.Bytes -> src.bytes
                        is ImageSource.DataUri -> Base64.decode(src.uri.substringAfter(","), Base64.DEFAULT)
                        else -> null
                    }
                if (bytes != null) {
                    val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    if (bmp != null) {
                        val w = el.widthMm?.let { (it * 2.834).toFloat() } ?: bmp.width.toFloat()
                        val h = el.heightMm?.let { (it * 2.834).toFloat() } ?: bmp.height.toFloat()
                        canvas.drawBitmap(bmp, null, android.graphics.RectF(x, y, x + w, y + h), null)
                        y += h + 6f
                    }
                }
            }

            is PdfElement.Table -> {
                val allRows = listOfNotNull(el.headerRow) + el.rows
                if (allRows.isEmpty()) return y
                // A spanned cell takes several columns, so the grid is the widest row's span total.
                val cols = allRows.maxOf { row -> row.cells.sumOf { it.colSpan } }
                val colWidth = maxWidth / cols
                allRows.forEach { row ->
                    val rowHeight = (row.cells.maxOfOrNull { it.style.size } ?: DEFAULT_SIZE) * ROW_HEIGHT + CELL_PAD
                    var cellX = x
                    row.cells.forEach { cell ->
                        val cellW = colWidth * cell.colSpan
                        canvas.drawRect(cellX, y, cellX + cellW, y + rowHeight, rule)
                        applyStyle(cell.style)
                        val inner = cellW - 2 * CELL_PAD
                        val text = fit(cell.content, inner)
                        val baseline = y + (rowHeight + cell.style.size * CAP_HEIGHT) / 2
                        canvas.drawText(
                            text,
                            alignedX(text, cellX + CELL_PAD, inner, cell.style.alignment),
                            baseline,
                            paint,
                        )
                        cellX += cellW
                    }
                    y += rowHeight
                }
                y += CELL_PAD
            }

            is PdfElement.Spacer -> {
                y += el.mm * 2.834f
            }

            PdfElement.Divider -> {
                canvas.drawLine(x, y + 2, x + maxWidth, y + 2, rule)
                y += 8f
            }

            // signals new page; v0.1 caller honors page breaks only at element boundaries
            PdfElement.PageBreak -> {
                y = Float.MAX_VALUE
            }

            is PdfElement.Html -> {
                // Native renderer cannot render HTML — emit a marker only.
                applyStyle(TextStyle(size = 6))
                canvas.drawText("[HTML content elided — use HTML route]", x, y + 6, paint)
                y += 12f
            }
        }
        return y
    }
}

private val DEFAULT_COLOR = Color.parseColor("#333333")
private val RULE_COLOR = Color.parseColor("#D7D3DC")
private const val RULE_WIDTH = 0.5f
private const val ITALIC_SKEW = -0.25f
private const val ELLIPSIS = "…"
private const val DEFAULT_SIZE = 8
private const val ROW_HEIGHT = 1.9f
private const val CELL_PAD = 4f
private const val CAP_HEIGHT = 0.7f
