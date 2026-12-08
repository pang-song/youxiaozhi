package com.knowcache.parser;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;

/**
 * 上传文档解析（D5）：TXT / MD 直读 UTF-8，PDF 用 PDFBox 3.0.4 逐页提取版式文本。
 *
 * <p><b>DOCX 明确不支持</b>（F04 范围边界），由上传入口在校验阶段直接返回 41300。</p>
 *
 * <p>PDF 页与页之间用换页符 {@code \f} 分隔，{@link TextChunker} 把它当作页边界，
 * 保证分块不会跨页。</p>
 */
public final class DocumentParser {

    /** 允许的上传类型白名单（小写、不含点）。 */
    public static final Set<String> SUPPORTED_EXTENSIONS = Set.of("txt", "md", "pdf");

    /** PDF 页分隔符（也出现在 PDFTextStripper 输出里）。 */
    public static final char PAGE_BREAK = '\f';

    private DocumentParser() {
    }

    /** 从文件名取小写扩展名；无扩展名返回空串。 */
    public static String extensionOf(String filename) {
        if (filename == null) {
            return "";
        }
        String name = filename.trim();
        int idx = name.lastIndexOf('.');
        if (idx < 0 || idx == name.length() - 1) {
            return "";
        }
        return name.substring(idx + 1).toLowerCase(Locale.ROOT);
    }

    /** 去掉扩展名作为缺省标题。 */
    public static String stripExtension(String filename) {
        if (filename == null || filename.isBlank()) {
            return "";
        }
        String name = filename.trim();
        int idx = name.lastIndexOf('.');
        return idx > 0 ? name.substring(0, idx) : name;
    }

    /**
     * 解析文档正文。
     *
     * @param extension 小写扩展名（txt/md/pdf）
     * @throws DocumentParseException 解析失败（空文件、损坏 PDF、扫描件无文本等）
     */
    public static String parse(String extension, byte[] bytes) throws DocumentParseException {
        if (bytes == null || bytes.length == 0) {
            throw new DocumentParseException("文件内容为空");
        }
        return switch (extension == null ? "" : extension.toLowerCase(Locale.ROOT)) {
            case "txt", "md" -> decodeUtf8(bytes);
            case "pdf" -> extractPdf(bytes);
            default -> throw new DocumentParseException(
                    "不支持的文件类型 ." + extension + "，仅支持 .txt/.md/.pdf");
        };
    }

    /** TXT/MD 直读 UTF-8（容忍 BOM）。 */
    private static String decodeUtf8(byte[] bytes) throws DocumentParseException {
        String text = new String(bytes, StandardCharsets.UTF_8);
        if (!text.isEmpty() && text.charAt(0) == '\uFEFF') {
            text = text.substring(1);
        }
        if (text.isBlank()) {
            throw new DocumentParseException("文件无可解析文本");
        }
        return text;
    }

    /** PDF 逐页提取文本，页间以 {@code \f} 连接。 */
    private static String extractPdf(byte[] bytes) throws DocumentParseException {
        try (PDDocument document = Loader.loadPDF(bytes)) {
            if (document.isEncrypted()) {
                throw new DocumentParseException("PDF 已加密，无法解析");
            }
            int pages = document.getNumberOfPages();
            if (pages == 0) {
                throw new DocumentParseException("PDF 没有任何页面");
            }
            PDFTextStripper stripper = new PDFTextStripper();
            StringBuilder sb = new StringBuilder();
            for (int page = 1; page <= pages; page++) {
                stripper.setStartPage(page);
                stripper.setEndPage(page);
                String pageText = stripper.getText(document);
                if (pageText == null || pageText.isBlank()) {
                    continue;
                }
                if (sb.length() > 0) {
                    sb.append(PAGE_BREAK);
                }
                sb.append(pageText.strip());
            }
            if (sb.length() == 0) {
                throw new DocumentParseException("PDF 未提取到文本（可能是扫描件，暂不支持 OCR）");
            }
            return sb.toString();
        } catch (IOException e) {
            throw new DocumentParseException("PDF 解析失败: " + e.getMessage(), e);
        }
    }
}
