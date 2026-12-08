package com.knowcache.rag;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 学校语料 md 的 front matter 解析与标题层级分块（W1b 入库用）。
 *
 * <p>分块规则（任务书 §3.1-W1b、D8）：
 * <ul>
 *   <li>按 ATX 标题（# ~ ######，实现覆盖任务书的 #/##/###）切 section，section 内按段落聚合；</li>
 *   <li>单块 ≤ {@value #MAX_CHUNK_CHARS} 字符（含标题路径前缀），超长段落按句读边界继续切；</li>
 *   <li>块文本 = 标题路径（用 " &gt; " 连接）+ 正文。</li>
 * </ul>
 */
public final class MarkdownChunker {

    /** 单块上限（含标题路径前缀）。 */
    public static final int MAX_CHUNK_CHARS = 1000;

    /** 标题路径前缀上限，避免超长标题挤占正文预算。 */
    private static final int MAX_PATH_CHARS = 300;

    private static final Pattern HEADING = Pattern.compile("^(#{1,6})\\s+(.+?)\\s*#*\\s*$");

    private MarkdownChunker() {
    }

    /** front matter 解析结果；字段缺失时为 null，body 为剥离 front matter 后的正文。 */
    public record Parsed(String title, String url, String column, String published, String body) {
    }

    /** 一个 chunk：heading = 标题路径（" &gt; " 连接，无前标题时为空串），content = 标题路径 + 正文。 */
    public record Chunk(String heading, String content) {
    }

    /** 剥离 front matter 并解析 title/url/column/published。没有 front matter 时原样返回正文。 */
    public static Parsed parse(String raw) {
        String text = raw.replace("\r\n", "\n");
        if (!text.startsWith("---\n")) {
            return new Parsed(null, null, null, null, text);
        }
        int lineStart = 4;
        int closeStart = -1;
        int closeEnd = -1;
        while (lineStart < text.length()) {
            int nl = text.indexOf('\n', lineStart);
            int lineEnd = nl < 0 ? text.length() : nl;
            if (text.substring(lineStart, lineEnd).strip().equals("---")) {
                closeStart = lineStart;
                closeEnd = nl < 0 ? text.length() : nl + 1;
                break;
            }
            if (nl < 0) {
                break;
            }
            lineStart = nl + 1;
        }
        if (closeStart < 0) {
            // front matter 没闭合：按无 front matter 处理，避免丢正文。
            return new Parsed(null, null, null, null, text);
        }
        String fmBlock = text.substring(4, closeStart);
        String body = text.substring(closeEnd);

        String title = null;
        String url = null;
        String column = null;
        String published = null;
        for (String line : fmBlock.split("\n")) {
            int colon = line.indexOf(':');
            if (colon <= 0) {
                continue;
            }
            String key = line.substring(0, colon).strip();
            String value = unquote(line.substring(colon + 1).strip());
            switch (key) {
                case "title" -> title = value;
                case "url" -> url = value;
                case "column" -> column = value;
                case "published" -> published = value;
                default -> { }
            }
        }
        return new Parsed(blankToNull(title), blankToNull(url), blankToNull(column),
                blankToNull(published), body);
    }

    /** 按标题层级 + 段落分块，块文本 = 标题路径 + 正文。 */
    public static List<Chunk> chunk(String body) {
        List<Chunk> out = new ArrayList<>();
        if (body == null || body.isBlank()) {
            return out;
        }
        List<String> headings = new ArrayList<>();
        List<String> paragraphs = new ArrayList<>();
        StringBuilder para = new StringBuilder();
        boolean inFence = false;

        for (String line : body.replace("\r\n", "\n").split("\n", -1)) {
            String stripped = line.strip();
            if (stripped.startsWith("```")) {
                inFence = !inFence;
                appendLine(para, stripped);
                continue;
            }
            Matcher heading = inFence ? null : HEADING.matcher(line);
            if (heading != null && heading.matches()) {
                flushParagraph(para, paragraphs);
                emitSection(out, headings, paragraphs);
                paragraphs.clear();
                int level = heading.group(1).length();
                while (headings.size() >= level) {
                    headings.remove(headings.size() - 1);
                }
                headings.add(heading.group(2).strip());
                continue;
            }
            if (stripped.isEmpty()) {
                flushParagraph(para, paragraphs);
                continue;
            }
            appendLine(para, stripped);
        }
        flushParagraph(para, paragraphs);
        emitSection(out, headings, paragraphs);
        return out;
    }

    private static void appendLine(StringBuilder para, String line) {
        if (para.length() > 0) {
            para.append('\n');
        }
        para.append(line);
    }

    private static void flushParagraph(StringBuilder para, List<String> paragraphs) {
        if (para.length() > 0) {
            paragraphs.add(para.toString());
            para.setLength(0);
        }
    }

    /** 把一个 section（标题路径 + 段落列表）聚合成若干 ≤ MAX_CHUNK_CHARS 的块。 */
    private static void emitSection(List<Chunk> out, List<String> headings, List<String> paragraphs) {
        if (paragraphs.isEmpty()) {
            return;
        }
        String path = headings.isEmpty() ? "" : cut(String.join(" > ", headings), MAX_PATH_CHARS);
        String prefix = path.isEmpty() ? "" : path + "\n";
        StringBuilder current = new StringBuilder();
        for (String paragraph : paragraphs) {
            for (String piece : splitToFit(paragraph, MAX_CHUNK_CHARS - prefix.length())) {
                int extra = current.length() == 0 ? piece.length() : 1 + piece.length();
                if (current.length() > 0
                        && prefix.length() + current.length() + extra > MAX_CHUNK_CHARS) {
                    out.add(makeChunk(path, prefix, current.toString()));
                    current.setLength(0);
                }
                if (current.length() > 0) {
                    current.append('\n');
                }
                current.append(piece);
            }
        }
        if (current.length() > 0) {
            out.add(makeChunk(path, prefix, current.toString()));
        }
    }

    private static Chunk makeChunk(String path, String prefix, String body) {
        return new Chunk(path, prefix.isEmpty() ? body : prefix + body);
    }

    /** 超长段落按句读边界切成 ≤ limit 的片段；找不到句读则硬切。 */
    private static List<String> splitToFit(String paragraph, int limit) {
        if (paragraph.length() <= limit) {
            return List.of(paragraph);
        }
        List<String> pieces = new ArrayList<>();
        int start = 0;
        while (start < paragraph.length()) {
            int end = Math.min(start + limit, paragraph.length());
            if (end >= paragraph.length()) {
                pieces.add(paragraph.substring(start));
                break;
            }
            int minBreak = start + Math.max(1, (int) (limit * 0.6));
            int cut = -1;
            for (int i = end - 1; i >= minBreak; i--) {
                if (isSentenceBreak(paragraph.charAt(i))) {
                    cut = i + 1;
                    break;
                }
            }
            if (cut < 0) {
                cut = end;
            }
            pieces.add(paragraph.substring(start, cut));
            start = cut;
        }
        return pieces;
    }

    private static boolean isSentenceBreak(char c) {
        return c == '。' || c == '！' || c == '？' || c == '；' || c == '…'
                || c == '!' || c == '?' || c == ';' || c == '\n';
    }

    private static String cut(String value, int max) {
        if (value == null || value.length() <= max) {
            return value;
        }
        return value.substring(0, max);
    }

    private static String unquote(String value) {
        if (value.length() >= 2) {
            char first = value.charAt(0);
            char last = value.charAt(value.length() - 1);
            if ((first == '"' && last == '"') || (first == '\'' && last == '\'')) {
                return value.substring(1, value.length() - 1).strip();
            }
        }
        return value;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }
}
