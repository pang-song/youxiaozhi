package com.knowcache.parser;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 知识库分块规则（W2c 自实现，D8）：
 *
 * <ul>
 *   <li>按<b>标题层级 + 段落</b>切分：Markdown {@code #}~{@code ######} 标题维护层级栈，
 *       标题路径 = 栈内各级标题用 " &gt; " 连接；PDF 的换页符 {@code \f} 是页边界（清空标题栈）；</li>
 *   <li>空行分段，段落按贪心累积成块，<b>单块 ≤ 1000 字符</b>（含标题路径），
 *       超长段落硬切；</li>
 *   <li><b>块文本 = 标题路径 + 正文</b>；</li>
 *   <li>{@code source_key = 基础键#seq}（幂等，配合 (doc_id,seq) 唯一键重建）；</li>
 *   <li>{@code search_text = 标题 + heading + content}（D8 FULLTEXT 口径）。</li>
 * </ul>
 */
public final class TextChunker {

    /** 单块上限（契约分块规则）。 */
    public static final int MAX_CHUNK_CHARS = 1000;
    /** 标题路径过长时给正文预留的最小预算。 */
    private static final int MIN_BODY_BUDGET = 200;
    /** 标题路径列上限（document_chunk.heading VARCHAR(512)）。 */
    private static final int MAX_HEADING_CHARS = 512;
    /** 段落分隔（累积时的换行数）。 */
    private static final int PARA_SEPARATOR = 2;

    private static final Pattern HEADING = Pattern.compile("^(#{1,6})\\s+(.+?)\\s*$");

    private TextChunker() {
    }

    /**
     * 把文档正文切成知识块。
     *
     * @param pageTitle     文档标题
     * @param sourceKeyBase 基础键（上传=upload:&lt;uuid&gt;；语料=文档 source_key/url）
     * @param sourceUrl     引用 URL，可空
     * @param text          已解析出的正文
     * @return 块列表（seq 连续从 0 开始）；正文为空时返回空列表
     */
    public static List<ChunkDraft> chunk(String pageTitle, String sourceKeyBase,
                                         String sourceUrl, String text) {
        List<ChunkDraft> out = new ArrayList<>();
        if (text == null || text.isBlank()) {
            return out;
        }
        String normalized = text.replace("\r\n", "\n").replace('\r', '\n');

        int seq = 0;
        for (Section section : splitSections(normalized)) {
            if (section.paragraphs.isEmpty()) {
                continue;
            }
            for (ChunkPiece piece : buildPieces(section)) {
                String content = piece.prefix().isEmpty()
                        ? piece.body()
                        : piece.prefix() + piece.body();
                if (content.isBlank()) {
                    continue;
                }
                String heading = section.headingPath.isEmpty() ? null : section.headingPath;
                String searchText = joinNonBlank(" ", pageTitle, heading, content);
                out.add(new ChunkDraft(
                        seq,
                        sourceKeyBase + "#" + seq,
                        pageTitle,
                        cut(heading, MAX_HEADING_CHARS),
                        content,
                        searchText,
                        sourceUrl,
                        "chunk-" + seq));
                seq++;
            }
        }
        return out;
    }

    // ------------------------------------------------------------------
    // 第一遍：行 → 小节（标题路径 + 段落列表）
    // ------------------------------------------------------------------

    private static List<Section> splitSections(String text) {
        List<Section> sections = new ArrayList<>();
        List<String> headingStack = new ArrayList<>();
        Section current = new Section(headingPath(headingStack));
        StringBuilder paragraph = new StringBuilder();

        for (String rawLine : text.split("\n", -1)) {
            String line = rawLine;
            int pageBreak;
            while ((pageBreak = line.indexOf(DocumentParser.PAGE_BREAK)) >= 0) {
                // PDF 页边界：\f 之前的残行先入段，然后收尾当前小节、标题栈清空
                String before = line.substring(0, pageBreak).strip();
                if (!before.isEmpty()) {
                    if (paragraph.length() > 0) {
                        paragraph.append('\n');
                    }
                    paragraph.append(before);
                }
                flushParagraph(current, paragraph);
                sections.add(current);
                headingStack.clear();
                current = new Section("");
                line = line.substring(pageBreak + 1);
            }
            Matcher matcher = HEADING.matcher(line);
            if (matcher.matches()) {
                flushParagraph(current, paragraph);
                sections.add(current);
                int level = matcher.group(1).length();
                while (headingStack.size() >= level) {
                    headingStack.remove(headingStack.size() - 1);
                }
                headingStack.add(matcher.group(2).trim());
                current = new Section(headingPath(headingStack));
                continue;
            }
            if (line.isBlank()) {
                flushParagraph(current, paragraph);
                continue;
            }
            if (paragraph.length() > 0) {
                paragraph.append('\n');
            }
            paragraph.append(line.strip());
        }
        flushParagraph(current, paragraph);
        sections.add(current);
        return sections;
    }

    private static void flushParagraph(Section section, StringBuilder paragraph) {
        if (paragraph.length() > 0) {
            section.paragraphs.add(paragraph.toString());
            paragraph.setLength(0);
        }
    }

    private static String headingPath(List<String> stack) {
        return String.join(" > ", stack);
    }

    // ------------------------------------------------------------------
    // 第二遍：小节 → ≤1000 字符的块（标题路径 + 正文）
    // ------------------------------------------------------------------

    private record ChunkPiece(String prefix, String body) {
    }

    private static List<ChunkPiece> buildPieces(Section section) {
        List<ChunkPiece> pieces = new ArrayList<>();
        String headingPath = section.headingPath;
        if (headingPath.length() > MAX_HEADING_CHARS) {
            headingPath = headingPath.substring(0, MAX_HEADING_CHARS);
        }
        String prefix = headingPath.isEmpty() ? "" : headingPath + "\n";
        int budget = MAX_CHUNK_CHARS - prefix.length();
        if (budget < MIN_BODY_BUDGET && !headingPath.isEmpty()) {
            // 标题路径太长：截断标题，给正文留出预算
            int keep = Math.max(0, MAX_CHUNK_CHARS - MIN_BODY_BUDGET - 1);
            headingPath = headingPath.substring(0, Math.min(headingPath.length(), keep));
            prefix = headingPath.isEmpty() ? "" : headingPath + "\n";
            budget = MAX_CHUNK_CHARS - prefix.length();
        }
        if (budget <= 0) {
            budget = MAX_CHUNK_CHARS;
            prefix = "";
        }

        StringBuilder body = new StringBuilder();
        for (String paragraph : section.paragraphs) {
            int pos = 0;
            while (pos < paragraph.length()) {
                int used = body.length();
                int room = budget - used;
                int separator = used == 0 ? 0 : PARA_SEPARATOR;
                if (room - separator <= 0) {
                    pieces.add(new ChunkPiece(prefix, body.toString()));
                    body.setLength(0);
                    continue;
                }
                int take = Math.min(paragraph.length() - pos, room - separator);
                if (take <= 0) {
                    pieces.add(new ChunkPiece(prefix, body.toString()));
                    body.setLength(0);
                    continue;
                }
                if (separator > 0) {
                    body.append("\n\n");
                }
                body.append(paragraph, pos, pos + take);
                pos += take;
            }
        }
        if (body.length() > 0) {
            pieces.add(new ChunkPiece(prefix, body.toString()));
        }
        return pieces;
    }

    // ------------------------------------------------------------------

    private static final class Section {
        final String headingPath;
        final List<String> paragraphs = new ArrayList<>();

        Section(String headingPath) {
            this.headingPath = headingPath;
        }
    }

    private static String joinNonBlank(String sep, String... parts) {
        StringBuilder sb = new StringBuilder();
        for (String part : parts) {
            if (part == null || part.isBlank()) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(sep);
            }
            sb.append(part.strip());
        }
        return sb.toString();
    }

    private static String cut(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }
}
