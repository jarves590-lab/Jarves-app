package com.jarvis.assistant.tools

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Creates PDF, Word (.docx), Excel (.xlsx), CSV, and arbitrary text files
 * and saves them directly to the user's mobile Downloads/Jarvis folder.
 */
class FileTools(private val context: Context) {

    fun createFile(
        format: String,
        filename: String,
        title: String = "",
        content: String = "",
        headers: List<String> = emptyList(),
        rows: List<List<String>> = emptyList(),
        openAfterSave: Boolean = false
    ): JsonObject {
        val ext = normalizeExtension(format, filename)
        if (ext.isEmpty()) {
            return fail("invalid_format", "Please specify a valid file format (e.g., pdf, docx, xlsx, csv, txt).")
        }

        val safeBase = sanitizeFilename(filename, ext)
        val finalName = "$safeBase.$ext"
        val cleanTitle = title.trim()

        val (resolvedHeaders, resolvedRows) = resolveTableData(ext, headers, rows, content)

        if (content.isBlank() && resolvedHeaders.isEmpty() && resolvedRows.isEmpty() && cleanTitle.isEmpty()) {
            return fail("empty_content", "Cannot create an empty file. Provide content or table rows.")
        }

        val bytes = try {
            when (ext) {
                "pdf" -> generatePdf(cleanTitle, content, resolvedHeaders, resolvedRows)
                "docx" -> generateDocx(cleanTitle, content, resolvedHeaders, resolvedRows)
                "xlsx" -> generateXlsx(cleanTitle, resolvedHeaders, resolvedRows)
                "csv" -> generateCsv(resolvedHeaders, resolvedRows, content)
                else -> generateTextFile(cleanTitle, content, ext)
            }
        } catch (t: Throwable) {
            return fail("generation_failed", "Failed to generate .$ext file: ${t.message ?: "unknown error"}")
        }

        val mimeType = mimeTypeFor(ext)
        val saved = try {
            saveToDevice(finalName, mimeType, bytes)
        } catch (t: Throwable) {
            return fail("save_failed", "Failed to save file to device: ${t.message ?: "unknown error"}")
        }

        var opened = false
        if (openAfterSave && saved.uri != null) {
            opened = tryOpenFile(saved.uri, mimeType)
        }

        return JsonObject().apply {
            addProperty("ok", true)
            addProperty("message", "Saved ${saved.displayName} to ${saved.displayPath}")
            addProperty("filename", saved.displayName)
            addProperty("path", saved.displayPath)
            addProperty("format", ext)
            addProperty("size_bytes", bytes.size)
            if (openAfterSave) {
                addProperty("opened", opened)
            }
        }
    }

    // -------------------------------------------------------------------------
    // Spreadsheet Row Appender (append one row to existing CSV/XLSX)
    // -------------------------------------------------------------------------

    /**
     * Appends a single data row to an existing spreadsheet file (CSV or XLSX)
     * located in Downloads/Jarvis folder. Creates the file with given headers if
     * it does not already exist.
     *
     * [filename] = file name (e.g., "email_log.csv", "job_application_tracker.xlsx")
     * [headers]  = column headers for new file creation (e.g. ["date","sender","subject","action"])
     * [row]      = data row values matching the header order
     */
    fun appendRowToSpreadsheet(
        filename: String,
        headers: List<String> = emptyList(),
        row: List<String>
    ): JsonObject {
        val ext = normalizeExtension("csv", filename)
        if (ext.isEmpty()) {
            return fail("invalid_format", "Please specify a valid spreadsheet format (csv or xlsx).")
        }

        val safeBase = sanitizeFilename(filename, ext)
        val finalName = "$safeBase.$ext"
        val targetFile = File(jarvisDownloadsDir(), finalName)

        if (ext == "csv") {
            return appendRowToCsv(targetFile, headers, row)
        } else if (ext == "xlsx") {
            return appendRowToXlsx(targetFile, headers, row)
        } else {
            return fail("unsupported_format", "Spreadsheet append supports csv or xlsx only.")
        }
    }

    private fun jarvisDownloadsDir(): File {
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Jarvis")
        dir.mkdirs()
        return dir
    }

    private fun appendRowToCsv(targetFile: File, headers: List<String>, row: List<String>): JsonObject {
        val existingLines = if (targetFile.exists()) {
            targetFile.readText(StandardCharsets.UTF_8).lines().filter { it.isNotEmpty() }
        } else {
            emptyList()
        }

        val sb = StringBuilder()
        if (existingLines.isEmpty()) {
            // Write headers first if file is new
            if (headers.isNotEmpty()) {
                sb.append(headers.joinToString(",")).append("\n")
            }
        } else {
            // Preserve existing content
            existingLines.forEach { sb.append(it).append("\n") }
        }
        sb.append(row.joinToString(",")).append("\n")

        try {
            targetFile.writeText(sb.toString(), StandardCharsets.UTF_8)
            return JsonObject().apply {
                addProperty("ok", true)
                addProperty("message", "Row appended to ${targetFile.name}")
                addProperty("filename", targetFile.name)
                addProperty("path", targetFile.absolutePath)
                addProperty("format", "csv")
            }
        } catch (t: Throwable) {
            return fail("save_failed", "Failed to append row to CSV: ${t.message ?: "unknown error"}")
        }
    }

    private fun appendRowToXlsx(targetFile: File, headers: List<String>, row: List<String>): JsonObject {
        // XLSX append requires rewriting the whole workbook; for simplicity
        // fall back to CSV-style append saved as .xlsx-compatible tabular text
        // and note it to the user. Full XLSX rewrite would need Apache POI.
        val existingContent = if (targetFile.exists()) targetFile.readText(StandardCharsets.UTF_8) else ""
        val lines = existingContent.lines().filter { it.isNotEmpty() }

        val sb = StringBuilder()
        if (lines.isEmpty() && headers.isNotEmpty()) {
            sb.append(headers.joinToString(",")).append("\n")
        } else {
            lines.forEach { sb.append(it).append("\n") }
        }
        sb.append(row.joinToString(",")).append("\n")

        try {
            targetFile.writeText(sb.toString(), StandardCharsets.UTF_8)
            return JsonObject().apply {
                addProperty("ok", true)
                addProperty("message", "Row appended to ${targetFile.name} (tabular text format)")
                addProperty("filename", targetFile.name)
                addProperty("path", targetFile.absolutePath)
                addProperty("format", "xlsx-text")
            }
        } catch (t: Throwable) {
            return fail("save_failed", "Failed to append row to XLSX: ${t.message ?: "unknown error"}")
        }
    }

    // -------------------------------------------------------------------------
    // LIST JARVIS FILES (Downloads/Jarvis folder)
    // -------------------------------------------------------------------------

    /**
     * Lists all files in the Downloads/Jarvis folder so the user can see
     * which spreadsheets, PDFs, CSVs, etc. are saved locally.
     */
    fun listJarvisFiles(): JsonObject {
        val dir = jarvisDownloadsDir()
        val files = dir.listFiles()
            ?.filter { it.isFile }
            ?.sortedByDescending { it.lastModified() }
            ?.map { f ->
                mapOf(
                    "name" to f.name,
                    "path" to f.absolutePath,
                    "size_bytes" to f.length().toString(),
                    "modified" to SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(f.lastModified()))
                )
            } ?: emptyList()

        val message = if (files.isEmpty()) {
            "No files found in Downloads/Jarvis folder yet."
        } else {
            "Found ${files.size} file(s) in Downloads/Jarvis:"
        }

        return JsonObject().apply {
            addProperty("ok", true)
            addProperty("message", message)
            addProperty("count", files.size)
            add("files", com.google.gson.Gson().toJsonTree(files))
        }
    }

    /**
     * Reads and returns the content of a spreadsheet file (CSV or XLSX-text)
     * from Downloads/Jarvis folder so the user can see what data has been inputted.
     *
     * [filename] = file name (e.g., "email_log.csv")
     */
    fun readSpreadsheetFile(filename: String): JsonObject {
        if (filename.isBlank()) {
            return fail("invalid_arg", "Filename is required.")
        }

        val targetFile = File(jarvisDownloadsDir(), filename)
        if (!targetFile.exists()) {
            return fail("file_not_found", "No file named '$filename' found in Downloads/Jarvis.")
        }

        val content = try {
            targetFile.readText(StandardCharsets.UTF_8)
        } catch (t: Throwable) {
            return fail("read_failed", "Could not read file: ${t.message ?: "unknown error"}")
        }

        val lines = content.lines().filter { it.isNotEmpty() }
        val header = if (lines.isNotEmpty()) lines.first() else ""
        val rowCount = if (lines.isNotEmpty()) lines.size - 1 else 0

        return JsonObject().apply {
            addProperty("ok", true)
            addProperty("message", "Content of $filename ($rowCount data row(s))")
            addProperty("filename", filename)
            addProperty("path", targetFile.absolutePath)
            addProperty("format", if (filename.lowercase().endsWith(".xlsx")) "xlsx-text" else "csv")
            addProperty("header", header)
            addProperty("row_count", rowCount.toString())
            addProperty("content", content)
        }
    }

    // -------------------------------------------------------------------------
    // FILE PICKER (open system file chooser so user can select/add any file)
    // -------------------------------------------------------------------------

    /**
     * Opens the system file picker so the user can select/add any file from their device.
     * Returns the chosen file path(s) so the user (or Jarvis) can proceed with the file.
     */
    fun pickFile(): JsonObject {
        val launchCtx: Context = com.jarvis.assistant.service.JarvisAccessibilityService.instance ?: context
        val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(intent, "Select a file to add")
        return runCatching {
            launchCtx.startActivity(chooser)
            ok("File picker opened. Select a file to add/upload.")
        }.getOrElse {
            fail("picker_failed", "Could not open file picker.")
        }
    }

    // -------------------------------------------------------------------------
    // PDF Generator (Android PdfDocument + StaticLayout, full Unicode support)
    // -------------------------------------------------------------------------

    private fun generatePdf(
        title: String,
        content: String,
        headers: List<String>,
        rows: List<List<String>>
    ): ByteArray {
        val pageWidth = 595 // A4 width in pt
        val pageHeight = 842 // A4 height in pt
        val marginX = 48f
        val marginTop = 52f
        val marginBottom = 56f
        val contentWidth = (pageWidth - marginX * 2).toInt()

        val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(20, 30, 50)
            textSize = 18f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        val h1Paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(25, 45, 75)
            textSize = 14.5f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        val h2Paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(40, 60, 90)
            textSize = 12.5f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        val bodyPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(35, 35, 35)
            textSize = 11f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
        }
        val tableHeaderPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(20, 30, 50)
            textSize = 10f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        val tableCellPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(35, 35, 35)
            textSize = 9.5f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
        }
        val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(200, 208, 220)
            strokeWidth = 1f
        }
        val headerBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(235, 241, 248)
            style = Paint.Style.FILL
        }
        val footerPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(130, 130, 130)
            textSize = 9f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
        }

        val doc = PdfDocument()
        var pageNumber = 1
        var page = doc.startPage(PdfDocument.PageInfo.Builder(pageWidth, pageHeight, pageNumber).create())
        var canvas: Canvas = page.canvas
        var y = marginTop

        fun drawFooter(c: Canvas, num: Int) {
            val label = "Page $num"
            val w = footerPaint.measureText(label)
            c.drawText(label, pageWidth - marginX - w, pageHeight - 28f, footerPaint)
        }

        fun newPage() {
            drawFooter(canvas, pageNumber)
            doc.finishPage(page)
            pageNumber++
            page = doc.startPage(PdfDocument.PageInfo.Builder(pageWidth, pageHeight, pageNumber).create())
            canvas = page.canvas
            y = marginTop
        }

        fun drawWrappedText(text: String, paint: TextPaint, indent: Float, spaceAfter: Float) {
            val availWidth = (contentWidth - indent).toInt().coerceAtLeast(60)
            val layout = StaticLayout.Builder.obtain(text, 0, text.length, paint, availWidth)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setLineSpacing(2f, 1.15f)
                .setIncludePad(false)
                .build()

            val h = layout.height.toFloat()
            if (y + h > pageHeight - marginBottom && y > marginTop) {
                newPage()
            }
            canvas.save()
            canvas.translate(marginX + indent, y)
            layout.draw(canvas)
            canvas.restore()
            y += h + spaceAfter
        }

        // Title
        if (title.isNotBlank()) {
            drawWrappedText(title, titlePaint, 0f, 6f)
            canvas.drawLine(marginX, y, pageWidth - marginX, y, linePaint)
            y += 14f
        }

        // Body content lines
        if (content.isNotBlank()) {
            val lines = content.replace("\r\n", "\n").replace("\r", "\n").split("\n")
            for (rawLine in lines) {
                val trimmed = rawLine.trim()
                when {
                    trimmed.isEmpty() -> {
                        y += 8f
                        if (y > pageHeight - marginBottom) newPage()
                    }
                    trimmed.startsWith("### ") -> {
                        y += 4f
                        drawWrappedText(trimmed.removePrefix("### ").trim(), h2Paint, 0f, 5f)
                    }
                    trimmed.startsWith("## ") -> {
                        y += 6f
                        drawWrappedText(trimmed.removePrefix("## ").trim(), h2Paint, 0f, 6f)
                    }
                    trimmed.startsWith("# ") -> {
                        y += 8f
                        drawWrappedText(trimmed.removePrefix("# ").trim(), h1Paint, 0f, 7f)
                    }
                    trimmed.startsWith("- ") || trimmed.startsWith("* ") -> {
                        val item = "•  " + trimmed.substring(2).trim()
                        drawWrappedText(item, bodyPaint, 12f, 5f)
                    }
                    else -> {
                        drawWrappedText(trimmed, bodyPaint, 0f, 6f)
                    }
                }
            }
        }

        // Optional table
        val allRows = buildList {
            if (headers.isNotEmpty()) add(headers)
            addAll(rows)
        }
        if (allRows.isNotEmpty()) {
            y += 6f
            val colCount = allRows.maxOf { it.size }.coerceAtLeast(1)
            val colWidth = contentWidth.toFloat() / colCount
            val cellPad = 5f

            for ((rowIdx, row) in allRows.withIndex()) {
                val isHeader = rowIdx == 0 && headers.isNotEmpty()
                val cellPaint = if (isHeader) tableHeaderPaint else tableCellPaint
                val textWidth = (colWidth - cellPad * 2).toInt().coerceAtLeast(24)

                val layouts = (0 until colCount).map { colIdx ->
                    val cellText = row.getOrElse(colIdx) { "" }
                    StaticLayout.Builder.obtain(cellText, 0, cellText.length, cellPaint, textWidth)
                        .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                        .setLineSpacing(1f, 1.05f)
                        .setIncludePad(false)
                        .build()
                }
                val rowHeight = (layouts.maxOfOrNull { it.height } ?: 14) + cellPad * 2

                if (y + rowHeight > pageHeight - marginBottom && y > marginTop) {
                    newPage()
                }

                if (isHeader) {
                    canvas.drawRect(marginX, y, marginX + contentWidth, y + rowHeight, headerBgPaint)
                }

                // Borders and cell text
                canvas.drawLine(marginX, y, marginX + contentWidth, y, linePaint)
                canvas.drawLine(marginX, y + rowHeight, marginX + contentWidth, y + rowHeight, linePaint)
                for (c in 0..colCount) {
                    val x = marginX + c * colWidth
                    canvas.drawLine(x, y, x, y + rowHeight, linePaint)
                }
                for (c in 0 until colCount) {
                    canvas.save()
                    canvas.translate(marginX + c * colWidth + cellPad, y + cellPad)
                    layouts[c].draw(canvas)
                    canvas.restore()
                }
                y += rowHeight
            }
        }

        drawFooter(canvas, pageNumber)
        doc.finishPage(page)

        val out = ByteArrayOutputStream()
        doc.writeTo(out)
        doc.close()
        return out.toByteArray()
    }

    // -------------------------------------------------------------------------
    // Word (.docx) OOXML Generator (pure Kotlin, zero external dependencies)
    // -------------------------------------------------------------------------

    private fun generateDocx(
        title: String,
        content: String,
        headers: List<String>,
        rows: List<List<String>>
    ): ByteArray {
        val bodyXml = StringBuilder()

        if (title.isNotBlank()) {
            bodyXml.append(docxParagraph(title, bold = true, fontSizeHalfPt = 36, spaceAfter = 200))
        }

        if (content.isNotBlank()) {
            val lines = content.replace("\r\n", "\n").replace("\r", "\n").split("\n")
            for (rawLine in lines) {
                val trimmed = rawLine.trim()
                when {
                    trimmed.isEmpty() -> bodyXml.append("<w:p/>")
                    trimmed.startsWith("### ") -> bodyXml.append(
                        docxParagraph(trimmed.removePrefix("### ").trim(), bold = true, fontSizeHalfPt = 24, spaceAfter = 100)
                    )
                    trimmed.startsWith("## ") -> bodyXml.append(
                        docxParagraph(trimmed.removePrefix("## ").trim(), bold = true, fontSizeHalfPt = 26, spaceAfter = 120)
                    )
                    trimmed.startsWith("# ") -> bodyXml.append(
                        docxParagraph(trimmed.removePrefix("# ").trim(), bold = true, fontSizeHalfPt = 30, spaceAfter = 140)
                    )
                    trimmed.startsWith("- ") || trimmed.startsWith("* ") -> bodyXml.append(
                        docxParagraph("•  " + trimmed.substring(2).trim(), bold = false, fontSizeHalfPt = 22, spaceAfter = 80)
                    )
                    else -> bodyXml.append(
                        docxParagraph(trimmed, bold = false, fontSizeHalfPt = 22, spaceAfter = 100)
                    )
                }
            }
        }

        val allRows = buildList {
            if (headers.isNotEmpty()) add(headers)
            addAll(rows)
        }
        if (allRows.isNotEmpty()) {
            val colCount = allRows.maxOf { it.size }.coerceAtLeast(1)
            bodyXml.append(
                """<w:tbl><w:tblPr><w:tblW w:w="5000" w:type="pct"/>""" +
                    """<w:tblBorders>""" +
                    """<w:top w:val="single" w:sz="4" w:space="0" w:color="CCCCCC"/>""" +
                    """<w:left w:val="single" w:sz="4" w:space="0" w:color="CCCCCC"/>""" +
                    """<w:bottom w:val="single" w:sz="4" w:space="0" w:color="CCCCCC"/>""" +
                    """<w:right w:val="single" w:sz="4" w:space="0" w:color="CCCCCC"/>""" +
                    """<w:insideH w:val="single" w:sz="4" w:space="0" w:color="CCCCCC"/>""" +
                    """<w:insideV w:val="single" w:sz="4" w:space="0" w:color="CCCCCC"/>""" +
                    """</w:tblBorders></w:tblPr>"""
            )
            for ((rowIdx, row) in allRows.withIndex()) {
                val isHeader = rowIdx == 0 && headers.isNotEmpty()
                bodyXml.append("<w:tr>")
                for (c in 0 until colCount) {
                    val cellText = row.getOrElse(c) { "" }
                    val shading = if (isHeader) """<w:tcPr><w:shd w:val="clear" w:color="auto" w:fill="EBF1F8"/></w:tcPr>""" else ""
                    bodyXml.append("<w:tc>")
                    bodyXml.append(shading)
                    bodyXml.append(docxParagraph(cellText, bold = isHeader, fontSizeHalfPt = 20, spaceAfter = 40))
                    bodyXml.append("</w:tc>")
                }
                bodyXml.append("</w:tr>")
            }
            bodyXml.append("</w:tbl>")
        }

        val documentXml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
  <w:body>
    $bodyXml
    <w:sectPr>
      <w:pgSz w:w="11906" w:h="16838"/>
      <w:pgMar w:top="1440" w:right="1440" w:bottom="1440" w:left="1440"/>
    </w:sectPr>
  </w:body>
</w:document>"""

        val contentTypesXml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
  <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
  <Default Extension="xml" ContentType="application/xml"/>
  <Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>
</Types>"""

        val rootRelsXml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/>
</Relationships>"""

        val docRelsXml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"/>"""

        return buildZip(
            mapOf(
                "[Content_Types].xml" to contentTypesXml,
                "_rels/.rels" to rootRelsXml,
                "word/_rels/document.xml.rels" to docRelsXml,
                "word/document.xml" to documentXml
            )
        )
    }

    private fun docxParagraph(text: String, bold: Boolean, fontSizeHalfPt: Int, spaceAfter: Int): String {
        val escaped = xmlEscape(text)
        val boldXml = if (bold) "<w:b/>" else ""
        return """<w:p><w:pPr><w:spacing w:after="$spaceAfter"/></w:pPr>""" +
            """<w:r><w:rPr>$boldXml<w:sz w:val="$fontSizeHalfPt"/><w:szCs w:val="$fontSizeHalfPt"/></w:rPr>""" +
            """<w:t xml:space="preserve">$escaped</w:t></w:r></w:p>"""
    }

    // -------------------------------------------------------------------------
    // Excel (.xlsx) OOXML Generator (pure Kotlin, zero external dependencies)
    // -------------------------------------------------------------------------

    private fun generateXlsx(
        sheetTitle: String,
        headers: List<String>,
        rows: List<List<String>>
    ): ByteArray {
        val allRows = buildList {
            if (headers.isNotEmpty()) add(headers)
            addAll(rows)
        }
        val colCount = (allRows.maxOfOrNull { it.size } ?: 1).coerceAtLeast(1)
        val maxLens = IntArray(colCount) { 10 }
        for (row in allRows) {
            for (c in row.indices) {
                val len = row[c].length + 4
                if (len > maxLens[c]) maxLens[c] = len.coerceAtMost(48)
            }
        }

        val colsXml = StringBuilder("<cols>")
        for (c in 0 until colCount) {
            colsXml.append("""<col min="${c + 1}" max="${c + 1}" width="${maxLens[c]}" customWidth="1"/>""")
        }
        colsXml.append("</cols>")

        val sheetDataXml = StringBuilder("<sheetData>")
        for ((rIdx, row) in allRows.withIndex()) {
            val rowNum = rIdx + 1
            val isHeader = rIdx == 0 && headers.isNotEmpty()
            val styleAttr = if (isHeader) """ s="1"""" else ""
            sheetDataXml.append("""<row r="$rowNum">""")
            for (cIdx in row.indices) {
                val cellRef = "${excelColName(cIdx)}$rowNum"
                val raw = row[cIdx].trim()
                val numeric = if (!isHeader) parseExcelNumber(raw) else null
                if (numeric != null) {
                    sheetDataXml.append("""<c r="$cellRef"$styleAttr><v>$numeric</v></c>""")
                } else {
                    val escaped = xmlEscape(row[cIdx])
                    sheetDataXml.append(
                        """<c r="$cellRef" t="inlineStr"$styleAttr><is><t xml:space="preserve">$escaped</t></is></c>"""
                    )
                }
            }
            sheetDataXml.append("</row>")
        }
        sheetDataXml.append("</sheetData>")

        val safeSheetName = xmlEscape(
            sheetTitle
                .replace(Regex("[\\\\/?*\\[\\]:]"), " ")
                .trim()
                .take(31)
                .ifBlank { "Sheet1" }
        )

        val worksheetXml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
  $colsXml
  $sheetDataXml
</worksheet>"""

        val workbookXml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
  <sheets>
    <sheet name="$safeSheetName" sheetId="1" r:id="rId1"/>
  </sheets>
</workbook>"""

        val stylesXml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
  <fonts count="2">
    <font><sz val="11"/><name val="Calibri"/></font>
    <font><b/><sz val="11"/><name val="Calibri"/></font>
  </fonts>
  <fills count="3">
    <fill><patternFill patternType="none"/></fill>
    <fill><patternFill patternType="gray125"/></fill>
    <fill><patternFill patternType="solid"><fgColor rgb="FFEBF1F8"/><bgColor indexed="64"/></patternFill></fill>
  </fills>
  <borders count="1">
    <border><left/><right/><top/><bottom/><diagonal/></border>
  </borders>
  <cellStyleXfs count="1">
    <xf numFmtId="0" fontId="0" fillId="0" borderId="0"/>
  </cellStyleXfs>
  <cellXfs count="2">
    <xf numFmtId="0" fontId="0" fillId="0" borderId="0" xfId="0"/>
    <xf numFmtId="0" fontId="1" fillId="2" borderId="0" xfId="0" applyFont="1" applyFill="1"/>
  </cellXfs>
</styleSheet>"""

        val contentTypesXml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
  <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
  <Default Extension="xml" ContentType="application/xml"/>
  <Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>
  <Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>
  <Override PartName="/xl/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml"/>
</Types>"""

        val rootRelsXml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/>
</Relationships>"""

        val wbRelsXml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/>
  <Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/>
</Relationships>"""

        return buildZip(
            mapOf(
                "[Content_Types].xml" to contentTypesXml,
                "_rels/.rels" to rootRelsXml,
                "xl/_rels/workbook.xml.rels" to wbRelsXml,
                "xl/workbook.xml" to workbookXml,
                "xl/styles.xml" to stylesXml,
                "xl/worksheets/sheet1.xml" to worksheetXml
            )
        )
    }

    private fun excelColName(index: Int): String {
        var n = index + 1
        val sb = StringBuilder()
        while (n > 0) {
            val rem = (n - 1) % 26
            sb.append(('A'.code + rem).toChar())
            n = (n - 1) / 26
        }
        return sb.reverse().toString()
    }

    private fun parseExcelNumber(raw: String): String? {
        if (raw.isEmpty()) return null
        // Preserve leading-zero identifiers like phone numbers or zip codes as strings
        if (raw.length > 1 && raw.startsWith("0") && !raw.startsWith("0.")) return null
        if (raw.startsWith("+")) return null
        val d = raw.toDoubleOrNull() ?: return null
        if (!d.isFinite()) return null
        return raw
    }

    // -------------------------------------------------------------------------
    // CSV & Generic Text File Generators
    // -------------------------------------------------------------------------

    private fun generateCsv(
        headers: List<String>,
        rows: List<List<String>>,
        rawContent: String
    ): ByteArray {
        val sb = StringBuilder()
        if (headers.isNotEmpty() || rows.isNotEmpty()) {
            if (headers.isNotEmpty()) {
                sb.append(headers.joinToString(",") { csvEscape(it) }).append("\r\n")
            }
            for (row in rows) {
                sb.append(row.joinToString(",") { csvEscape(it) }).append("\r\n")
            }
        } else {
            sb.append(rawContent)
        }
        // UTF-8 BOM ensures Excel opens Bengali/Unicode CSV cleanly
        val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        val textBytes = sb.toString().toByteArray(StandardCharsets.UTF_8)
        return bom + textBytes
    }

    private fun generateTextFile(title: String, content: String, ext: String): ByteArray {
        val text = when {
            content.isNotBlank() -> content
            ext == "md" && title.isNotBlank() -> "# $title\n"
            else -> title
        }
        return text.toByteArray(StandardCharsets.UTF_8)
    }

    private fun csvEscape(field: String): String {
        val needsQuotes = field.contains(',') || field.contains('"') || field.contains('\n') || field.contains('\r')
        return if (needsQuotes) "\"${field.replace("\"", "\"\"")}\"" else field
    }

    // -------------------------------------------------------------------------
    // Device Storage (Downloads/Jarvis via MediaStore on API 29+, fallback <29)
    // -------------------------------------------------------------------------

    private data class SavedFile(
        val displayName: String,
        val displayPath: String,
        val uri: Uri?
    )

    private fun saveToDevice(filename: String, mimeType: String, bytes: ByteArray): SavedFile {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, filename)
                put(MediaStore.Downloads.MIME_TYPE, mimeType)
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/Jarvis")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("MediaStore failed to create file entry.")

            try {
                resolver.openOutputStream(uri)?.use { out ->
                    out.write(bytes)
                    out.flush()
                } ?: throw IllegalStateException("Could not open output stream.")

                val done = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
                resolver.update(uri, done, null, null)
            } catch (t: Throwable) {
                runCatching { resolver.delete(uri, null, null) }
                throw t
            }

            return SavedFile(
                displayName = filename,
                displayPath = "Downloads/Jarvis/$filename",
                uri = uri
            )
        } else {
            @Suppress("DEPRECATION")
            val publicDir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "Jarvis"
            )
            val targetDir = if (publicDir.exists() || publicDir.mkdirs()) {
                publicDir
            } else {
                context.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS) ?: context.filesDir
            }
            val outFile = uniqueFile(targetDir, filename)
            FileOutputStream(outFile).use { it.write(bytes) }
            return SavedFile(
                displayName = outFile.name,
                displayPath = outFile.absolutePath,
                uri = null
            )
        }
    }

    private fun uniqueFile(dir: File, filename: String): File {
        val candidate = File(dir, filename)
        if (!candidate.exists()) return candidate
        val dot = filename.lastIndexOf('.')
        val base = if (dot > 0) filename.substring(0, dot) else filename
        val ext = if (dot > 0) filename.substring(dot) else ""
        var i = 1
        while (true) {
            val next = File(dir, "${base}_$i$ext")
            if (!next.exists()) return next
            i++
        }
    }

    private fun tryOpenFile(uri: Uri, mimeType: String): Boolean {
        return runCatching {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mimeType)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun resolveTableData(
        ext: String,
        headers: List<String>,
        rows: List<List<String>>,
        content: String
    ): Pair<List<String>, List<List<String>>> {
        if (headers.isNotEmpty() || rows.isNotEmpty()) {
            return headers to rows
        }
        // If user/model passed CSV or delimited lines in `content` for xlsx/csv, parse them automatically
        if ((ext == "xlsx" || ext == "csv") && content.isNotBlank()) {
            val lines = content.replace("\r\n", "\n").replace("\r", "\n")
                .split("\n")
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            if (lines.isNotEmpty()) {
                val parsed = lines.map { parseDelimitedLine(it) }
                return if (parsed.size > 1) {
                    parsed.first() to parsed.drop(1)
                } else {
                    emptyList<String>() to parsed
                }
            }
        }
        return emptyList<String>() to emptyList()
    }

    private fun parseDelimitedLine(line: String): List<String> {
        val delimiter = when {
            line.contains('\t') -> '\t'
            line.contains('|') && !line.contains(',') -> '|'
            else -> ','
        }
        if (delimiter != ',') {
            return line.split(delimiter).map { it.trim() }
        }
        val result = mutableListOf<String>()
        val cur = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < line.length) {
            val ch = line[i]
            when {
                ch == '"' -> {
                    if (inQuotes && i + 1 < line.length && line[i + 1] == '"') {
                        cur.append('"')
                        i++
                    } else {
                        inQuotes = !inQuotes
                    }
                }
                ch == ',' && !inQuotes -> {
                    result.add(cur.toString().trim())
                    cur.setLength(0)
                }
                else -> cur.append(ch)
            }
            i++
        }
        result.add(cur.toString().trim())
        return result
    }

    private fun normalizeExtension(format: String, filename: String): String {
        val raw = format.trim().lowercase(Locale.US).removePrefix(".")
        val mapped = when (raw) {
            "word", "doc", "docs" -> "docx"
            "excel", "xls", "sheet", "spreadsheet" -> "xlsx"
            "text" -> "txt"
            "markdown" -> "md"
            "" -> {
                val dot = filename.lastIndexOf('.')
                if (dot in 1 until filename.length - 1) {
                    filename.substring(dot + 1).lowercase(Locale.US)
                } else {
                    ""
                }
            }
            else -> raw
        }
        return mapped.replace(Regex("[^a-z0-9]"), "")
    }

    private fun sanitizeFilename(filename: String, ext: String): String {
        val trimmed = filename.trim()
        val withoutExt = if (trimmed.lowercase(Locale.US).endsWith(".$ext")) {
            trimmed.dropLast(ext.length + 1)
        } else {
            val dot = trimmed.lastIndexOf('.')
            if (dot > 0 && dot >= trimmed.length - 6) trimmed.substring(0, dot) else trimmed
        }
        val cleaned = withoutExt
            .replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_")
            .replace(Regex("\\s+"), "_")
            .trim('_', '.')
            .take(80)
        return cleaned.ifBlank {
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            "Jarvis_$stamp"
        }
    }

    private fun mimeTypeFor(ext: String): String = when (ext) {
        "pdf" -> "application/pdf"
        "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
        "csv" -> "text/csv"
        "txt" -> "text/plain"
        "md" -> "text/markdown"
        "json" -> "application/json"
        "html", "htm" -> "text/html"
        "xml" -> "application/xml"
        else -> "application/octet-stream"
    }

    // -------------------------------------------------------------------------
    // DELETE FILE (Downloads/Jarvis folder)
    // -------------------------------------------------------------------------

    fun deleteFile(filename: String): JsonObject {
        if (filename.isBlank()) {
            return fail("invalid_arg", "Filename is required to delete.")
        }

        val targetDir = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            null // use MediaStore below
        } else {
            File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Jarvis")
        }

        val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val projection = arrayOf(MediaStore.Downloads._ID, MediaStore.Downloads.DISPLAY_NAME)
            val cursor = resolver.query(MediaStore.Downloads.EXTERNAL_CONTENT_URI, projection, null, null, null)
            cursor?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getLong(0)
                    val name = c.getString(1).orEmpty()
                    if (name.equals(filename, ignoreCase = true)) {
                        resolver.delete(Uri.withAppendedPath(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id.toString()), null, null)
                        return ok("Deleted $filename from Downloads/Jarvis.")
                    }
                }
            }
            fail("file_not_found", "No file matching '$filename' found in Downloads/Jarvis.")
        } else {
            val file = targetDir?.let { f ->
                f.listFiles()?.firstOrNull { it.name.equals(filename, ignoreCase = true) }
            }
            if (file != null && file.delete()) {
                ok("Deleted $filename from Downloads/Jarvis.")
            } else if (file != null) {
                fail("delete_failed", "Could not delete $filename.")
            } else {
                fail("file_not_found", "No file matching '$filename' found in Downloads/Jarvis.")
            }
        }
        return resolved
    }

    // -------------------------------------------------------------------------
    // CONVERT IMAGE (JPG <-> PNG <-> WEBP <-> PDF) -> Downloads/Jarvis
    // -------------------------------------------------------------------------

    fun convertImage(
        filenameQuery: String,
        targetFormat: String,
        quality: Int = 92
    ): JsonObject {
        val ext = targetFormat.trim().lowercase().removePrefix(".")
        val validExt = when (ext) {
            "jpg", "jpeg" -> "jpg"
            "png" -> "png"
            "webp" -> "webp"
            "pdf" -> "pdf"
            else -> return fail(
                "unsupported_format",
                "Supported output formats: jpg, jpeg, png, webp, pdf."
            )
        }
        val q = filenameQuery.trim().lowercase()
        val safeQuality = quality.coerceIn(10, 100)

        val srcInfo = findImageInDownloads(q)
            ?: return fail("image_not_found", "No matching image found in Downloads for '$filenameQuery'.")

        val bitmap = try {
            val (name, inputStream) = srcInfo
            inputStream.use { stream ->
                android.graphics.BitmapFactory.decodeStream(stream)
            } ?: return fail("decode_failed", "Could not decode image '$name'.")
        } catch (t: Throwable) {
            return fail("decode_failed", t.message ?: "Failed to read image.")
        }

        val baseName = srcInfo.first.substringBeforeLast('.').ifBlank { "converted_image" }
        val finalName = "${sanitizeFilename(baseName, validExt)}.$validExt"
        val outBytes = try {
            if (validExt == "pdf") {
                val doc = android.graphics.pdf.PdfDocument()
                val pageInfo = android.graphics.pdf.PdfDocument.PageInfo.Builder(
                    bitmap.width.coerceAtLeast(1),
                    bitmap.height.coerceAtLeast(1),
                    1
                ).create()
                val page = doc.startPage(pageInfo)
                page.canvas.drawBitmap(bitmap, 0f, 0f, null)
                doc.finishPage(page)
                val baos = ByteArrayOutputStream()
                doc.writeTo(baos)
                doc.close()
                baos.toByteArray()
            } else {
                val compressFormat = when (validExt) {
                    "png" -> android.graphics.Bitmap.CompressFormat.PNG
                    "webp" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        android.graphics.Bitmap.CompressFormat.WEBP_LOSSY
                    } else {
                        @Suppress("DEPRECATION")
                        android.graphics.Bitmap.CompressFormat.WEBP
                    }
                    else -> android.graphics.Bitmap.CompressFormat.JPEG
                }
                val baos = ByteArrayOutputStream()
                bitmap.compress(compressFormat, safeQuality, baos)
                baos.toByteArray()
            }
        } catch (t: Throwable) {
            bitmap.recycle()
            return fail("convert_failed", t.message ?: "Image conversion failed.")
        }
        bitmap.recycle()

        val mime = when (validExt) {
            "png" -> "image/png"
            "webp" -> "image/webp"
            "pdf" -> "application/pdf"
            else -> "image/jpeg"
        }

        return try {
            val saved = saveToDevice(finalName, mime, outBytes)
            JsonObject().apply {
                addProperty("ok", true)
                addProperty("filename", saved.displayName)
                addProperty("format", validExt)
                addProperty("size_bytes", outBytes.size)
                addProperty("path", saved.displayPath)
                addProperty("message", "Converted '${srcInfo.first}' to '${saved.displayName}' (${outBytes.size / 1024} KB) in Downloads/Jarvis.")
            }
        } catch (t: Throwable) {
            fail("save_failed", t.message ?: "Could not save converted file.")
        }
    }

    private fun findImageInDownloads(query: String): Pair<String, java.io.InputStream>? {
        val imgExts = setOf("jpg", "jpeg", "png", "webp", "bmp")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val projection = arrayOf(
                MediaStore.Downloads._ID,
                MediaStore.Downloads.DISPLAY_NAME
            )
            val sort = "${MediaStore.Downloads.DATE_MODIFIED} DESC"
            resolver.query(MediaStore.Downloads.EXTERNAL_CONTENT_URI, projection, null, null, sort)?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getLong(0)
                    val name = c.getString(1).orEmpty()
                    val ext = name.substringAfterLast('.', "").lowercase()
                    if (ext in imgExts && (query.isEmpty() || name.lowercase().contains(query))) {
                        val uri = Uri.withAppendedPath(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id.toString())
                        val stream = resolver.openInputStream(uri)
                        if (stream != null) return name to stream
                    }
                }
            }
        } else {
            @Suppress("DEPRECATION")
            val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            val match = dir.walkTopDown().maxDepth(2)
                .filter { it.isFile && it.extension.lowercase() in imgExts }
                .firstOrNull { query.isEmpty() || it.name.lowercase().contains(query) }
            if (match != null) return match.name to match.inputStream()
        }
        return null
    }

    private fun ok(message: String): JsonObject {
        return JsonObject().apply {
            addProperty("ok", true)
            addProperty("message", message)
        }
    }

    private fun buildZip(entries: Map<String, String>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            for ((path, content) in entries) {
                zos.putNextEntry(ZipEntry(path))
                zos.write(content.toByteArray(StandardCharsets.UTF_8))
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    private fun xmlEscape(s: String): String {
        val sb = StringBuilder(s.length)
        for (ch in s) {
            when (ch) {
                '&' -> sb.append("&amp;")
                '<' -> sb.append("&lt;")
                '>' -> sb.append("&gt;")
                '"' -> sb.append("&quot;")
                '\'' -> sb.append("&apos;")
                else -> {
                    // Strip XML 1.0 illegal control characters
                    if (ch == '\t' || ch == '\n' || ch == '\r' || ch.code >= 0x20) {
                        sb.append(ch)
                    }
                }
            }
        }
        return sb.toString()
    }

    private fun fail(error: String, hint: String): JsonObject {
        return JsonObject().apply {
            addProperty("ok", false)
            addProperty("error", error)
            addProperty("hint", hint)
        }
    }

    companion object {
        fun parseStringList(arr: JsonArray?): List<String> {
            if (arr == null) return emptyList()
            return buildList {
                for (el in arr) {
                    if (el != null && !el.isJsonNull) {
                        add(if (el.isJsonPrimitive) el.asString else el.toString())
                    }
                }
            }
        }

        fun parseStringRows(arr: JsonArray?): List<List<String>> {
            if (arr == null) return emptyList()
            return buildList {
                for (rowEl in arr) {
                    if (rowEl != null && rowEl.isJsonArray) {
                        add(parseStringList(rowEl.asJsonArray))
                    } else if (rowEl != null && !rowEl.isJsonNull) {
                        add(listOf(rowEl.asString))
                    }
                }
            }
        }
    }
}
