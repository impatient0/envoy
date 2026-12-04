package com.impatient0.envoy.media;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import org.apache.poi.openxml4j.exceptions.InvalidFormatException;
import org.apache.poi.openxml4j.opc.OPCPackage;
import org.apache.poi.openxml4j.opc.PackageAccess;
import org.apache.poi.openxml4j.util.ZipSecureFile;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.FormulaError;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.xwpf.usermodel.IBodyElement;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableCell;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;

/**
 * Hardened Apache POI OOXML {@link JailedDocContentExtractor} for {@code .docx} and {@code .xlsx}
 * enforcing {@link ZipSecureFile} zip-bomb limits, bounded traversal caps, and cached-only cell reads
 * without formula evaluation (ADR 0004 §1–2).
 */
public final class OfficeJailedDocExtractor implements JailedDocContentExtractor {

    public static final Set<String> SUPPORTED_EXTENSIONS = Set.of(".docx", ".xlsx");

    static final int MAX_DOCX_BODY_ELEMENTS = 10_000;
    static final int MAX_TABLE_ROWS = 5_000;
    static final int MAX_SHEETS = 50;
    static final int MAX_ROWS_PER_SHEET = 5_000;
    static final int MAX_CELLS_PER_ROW = 256;

    static {
        configureZipSecurityLimits();
    }

    static void configureZipSecurityLimits() {
        // ADR 0004 §2: Harden OOXML ZIP container parsing against zip bombs and oversized entries.
        ZipSecureFile.setMinInflateRatio(0.01d);
        ZipSecureFile.setMaxEntrySize(20L * 1024 * 1024);
        ZipSecureFile.setMaxFileCount(1000L);
        ZipSecureFile.setMaxTextSize(10L * 1024 * 1024);
    }

    @Override
    public boolean supportsExtension(String normalizedExtension) {
        if (normalizedExtension == null || normalizedExtension.isBlank()) {
            return false;
        }
        return SUPPORTED_EXTENSIONS.contains(normalizedExtension.toLowerCase(Locale.ROOT));
    }

    @Override
    public ExtractedDocContent extract(Path canonicalFile, int maxReadBytes) throws IOException {
        Objects.requireNonNull(canonicalFile, "canonicalFile must not be null");
        if (maxReadBytes <= 0) {
            throw new IllegalArgumentException("maxReadBytes must be positive");
        }
        configureZipSecurityLimits();
        Path fileName = canonicalFile.getFileName();
        String name = fileName == null ? "" : fileName.toString().toLowerCase(Locale.ROOT);
        if (name.endsWith(".docx")) {
            try (OPCPackage pkg = OPCPackage.open(canonicalFile.toFile(), PackageAccess.READ);
                    XWPFDocument doc = new XWPFDocument(pkg)) {
                return extractFromDocx(doc, maxReadBytes);
            } catch (InvalidFormatException | RuntimeException ex) {
                throw new IOException("Failed to parse DOCX document: " + ex.getMessage(), ex);
            }
        }
        if (name.endsWith(".xlsx")) {
            try (OPCPackage pkg = OPCPackage.open(canonicalFile.toFile(), PackageAccess.READ);
                    XSSFWorkbook workbook = new XSSFWorkbook(pkg)) {
                return extractFromXlsx(workbook, maxReadBytes);
            } catch (InvalidFormatException | RuntimeException ex) {
                throw new IOException("Failed to parse XLSX document: " + ex.getMessage(), ex);
            }
        }
        throw new IllegalArgumentException("Unsupported Office extension for file: " + name);
    }

    public ExtractedDocContent extractDocx(byte[] docxBytes, int maxReadBytes) throws IOException {
        Objects.requireNonNull(docxBytes, "docxBytes must not be null");
        if (maxReadBytes <= 0) {
            throw new IllegalArgumentException("maxReadBytes must be positive");
        }
        configureZipSecurityLimits();
        try (ByteArrayInputStream in = new ByteArrayInputStream(docxBytes);
                XWPFDocument doc = new XWPFDocument(in)) {
            return extractFromDocx(doc, maxReadBytes);
        } catch (RuntimeException ex) {
            throw new IOException("Failed to parse DOCX document: " + ex.getMessage(), ex);
        }
    }

    public ExtractedDocContent extractXlsx(byte[] xlsxBytes, int maxReadBytes) throws IOException {
        Objects.requireNonNull(xlsxBytes, "xlsxBytes must not be null");
        if (maxReadBytes <= 0) {
            throw new IllegalArgumentException("maxReadBytes must be positive");
        }
        configureZipSecurityLimits();
        try (ByteArrayInputStream in = new ByteArrayInputStream(xlsxBytes);
                XSSFWorkbook workbook = new XSSFWorkbook(in)) {
            return extractFromXlsx(workbook, maxReadBytes);
        } catch (RuntimeException ex) {
            throw new IOException("Failed to parse XLSX document: " + ex.getMessage(), ex);
        }
    }

    private static ExtractedDocContent extractFromDocx(XWPFDocument doc, int maxReadBytes) {
        PdfJailedDocExtractor.BoundedUtf8Writer writer = new PdfJailedDocExtractor.BoundedUtf8Writer(maxReadBytes);
        List<IBodyElement> elements = doc.getBodyElements();
        int elementCount = 0;
        for (IBodyElement element : elements) {
            if (writer.isTruncated()) {
                break;
            }
            if (++elementCount > MAX_DOCX_BODY_ELEMENTS) {
                writer.markTruncated();
                break;
            }
            if (element instanceof XWPFParagraph paragraph) {
                String text = paragraph.getText();
                if (text != null && !text.isBlank()) {
                    writer.writeLine(text);
                }
            } else if (element instanceof XWPFTable table) {
                extractDocxTable(table, writer);
            }
        }
        return new ExtractedDocContent(writer.content(), writer.isTruncated());
    }

    private static void extractDocxTable(XWPFTable table, PdfJailedDocExtractor.BoundedUtf8Writer writer) {
        int rowCount = 0;
        for (XWPFTableRow row : table.getRows()) {
            if (writer.isTruncated()) {
                return;
            }
            if (++rowCount > MAX_TABLE_ROWS) {
                writer.markTruncated();
                return;
            }
            List<XWPFTableCell> cells = row.getTableCells();
            int cellLimit = Math.min(cells.size(), MAX_CELLS_PER_ROW);
            List<String> values = new ArrayList<>(cellLimit);
            for (int i = 0; i < cellLimit; i++) {
                String raw = cells.get(i).getText();
                String normalized = raw == null ? "" : raw.replaceAll("\\s+", " ").trim();
                values.add(normalized);
            }
            trimTrailingBlankCells(values);
            if (!values.isEmpty()) {
                writer.writeLine(String.join("\t", values));
            }
            if (!writer.isTruncated() && cells.size() > cellLimit) {
                writer.markTruncated();
                return;
            }
        }
    }

    private static ExtractedDocContent extractFromXlsx(XSSFWorkbook workbook, int maxReadBytes) {
        PdfJailedDocExtractor.BoundedUtf8Writer writer = new PdfJailedDocExtractor.BoundedUtf8Writer(maxReadBytes);
        // ADR 0004 §2: Read cached formula values only; never instantiate or invoke FormulaEvaluator.
        DataFormatter formatter = new DataFormatter(Locale.ROOT);
        formatter.setUseCachedValuesForFormulaCells(true);

        int totalSheets = workbook.getNumberOfSheets();
        int sheetLimit = Math.min(totalSheets, MAX_SHEETS);
        for (int s = 0; s < sheetLimit && !writer.isTruncated(); s++) {
            Sheet sheet = workbook.getSheetAt(s);
            writer.writeLine("=== Sheet: " + sheet.getSheetName() + " ===");

            int rowCount = 0;
            Iterator<Row> rowIterator = sheet.rowIterator();
            while (rowIterator.hasNext() && !writer.isTruncated()) {
                Row row = rowIterator.next();
                if (++rowCount > MAX_ROWS_PER_SHEET) {
                    writer.markTruncated();
                    break;
                }
                short lastCellNum = row.getLastCellNum();
                if (lastCellNum <= 0) {
                    continue;
                }
                int cellLimit = Math.min(lastCellNum, MAX_CELLS_PER_ROW);
                List<String> values = new ArrayList<>(cellLimit);
                for (int c = 0; c < cellLimit; c++) {
                    Cell cell = row.getCell(c, Row.MissingCellPolicy.RETURN_BLANK_AS_NULL);
                    values.add(formatCellCachedOnly(cell, formatter));
                }
                trimTrailingBlankCells(values);
                if (!values.isEmpty()) {
                    writer.writeLine(String.join("\t", values));
                }
                if (!writer.isTruncated() && hasNonBlankCellFrom(row, cellLimit, lastCellNum, formatter)) {
                    writer.markTruncated();
                    break;
                }
            }
        }
        if (!writer.isTruncated() && totalSheets > sheetLimit) {
            writer.markTruncated();
        }
        return new ExtractedDocContent(writer.content(), writer.isTruncated());
    }

    private static boolean hasNonBlankCellFrom(Row row, int startCol, int endCol, DataFormatter formatter) {
        for (int c = startCol; c < endCol; c++) {
            Cell cell = row.getCell(c, Row.MissingCellPolicy.RETURN_BLANK_AS_NULL);
            if (!formatCellCachedOnly(cell, formatter).isEmpty()) {
                return true;
            }
        }
        return false;
    }

    private static String formatCellCachedOnly(Cell cell, DataFormatter formatter) {
        if (cell == null) {
            return "";
        }
        if (cell.getCellType() == CellType.FORMULA) {
            CellType cachedType = cell.getCachedFormulaResultType();
            if (cachedType == CellType._NONE || cachedType == CellType.BLANK) {
                return "";
            }
            if (cachedType == CellType.ERROR) {
                return FormulaError.forInt(cell.getErrorCellValue()).getString();
            }
        }
        String formatted = formatter.formatCellValue(cell);
        return formatted == null ? "" : formatted.replaceAll("[\\r\\n]+", " ").trim();
    }

    private static void trimTrailingBlankCells(List<String> values) {
        while (!values.isEmpty() && values.getLast().isEmpty()) {
            values.removeLast();
        }
    }
}
