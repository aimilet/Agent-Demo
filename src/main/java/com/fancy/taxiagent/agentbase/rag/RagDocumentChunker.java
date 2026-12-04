/** 原文分块：按 Markdown 章节和段落优先切分，长段按 token 限制分窗，保留同章节重叠与源文件行号。 */
package com.fancy.taxiagent.agentbase.rag;

import com.fancy.taxiagent.agentbase.memory.ContextTokenBudget;
import com.fancy.taxiagent.config.RagProperties;
import org.springframework.stereotype.Component;
import java.util.*;
import java.util.regex.Pattern;

@Component
public class RagDocumentChunker {
    private static final Pattern HEADING = Pattern.compile("^ {0,3}(#{1,6})(?:[ \\t]+(.*?)|[ \\t]*)$");
    private static final Pattern FENCE = Pattern.compile("^ {0,3}(\\x60{3,}|~{3,})(.*)$");
    private static final Pattern SETEXT = Pattern.compile("^ {0,3}(=+|-+)[ \\t]*$");
    private final RagProperties properties;
    private final ContextTokenBudget budget;
    public record Chunk(int ordinal, String section, int startLine, int endLine, String content) {}
    private record Section(int start, int end, String path, boolean body) {}
    private record Line(int start, String text) {}

    public RagDocumentChunker(RagProperties properties, ContextTokenBudget budget) { this.properties = properties; this.budget = budget; }

    /** 输入已由上传边界规范化；切分不跨章节，片段引用对应原文件的行号。 */
    public List<Chunk> split(String text, boolean markdown) {
        if (text == null || text.isBlank() || text.codePointCount(0, text.length()) > properties.getMaxTextChars())
            throw new IllegalArgumentException("文档正文为空或超过长度限制");
        List<Line> lines = lines(text);
        List<Integer> starts = lines.stream().map(Line::start).toList();
        List<Chunk> chunks = new ArrayList<>();
        List<Section> sections = markdown ? sections(lines, text.length()) : List.of(new Section(0, text.length(), "", true));
        for (Section section : sections) {
            if (!section.body()) continue;
            int cursor = section.start();
            while (cursor < section.end()) {
                int cap = Math.min(section.end(), cursor + properties.getChunkMaxChars());
                if (cap < section.end() && Character.isHighSurrogate(text.charAt(cap - 1))) cap--;
                String prefix = budget.prefix(text.substring(cursor, cap), properties.getChunkMaxTokens());
                if (prefix.isEmpty()) throw new IllegalArgumentException("片段预算无法保留一个 Unicode 字符");
                int end = cursor + prefix.length();
                // 余下正文可完整放入时不再提前按换行拆开，避免短资料出现无意义的小片段。
                if (end < section.end()) end = cursor + preferredEnd(prefix);
                int left = cursor, right = end;
                while (left < right && Character.isWhitespace(text.charAt(left))) left++;
                while (right > left && Character.isWhitespace(text.charAt(right - 1))) right--;
                if (left < right) {
                    if (chunks.size() >= properties.getMaxChunks()) throw new IllegalArgumentException("文档超过可处理片段数量");
                    chunks.add(new Chunk(chunks.size(), section.path(), lineAt(starts, left), lineAt(starts, right - 1), text.substring(left, right)));
                }
                if (end == section.end()) break;
                int next = overlapStart(text, cursor, end);
                cursor = next > cursor ? next : end;
            }
        }
        if (chunks.isEmpty()) throw new IllegalArgumentException("文档没有可检索的正文");
        return List.copyOf(chunks);
    }

    /** 只给向量模型附加有界标题和章节；完整出处继续保存在片段元数据中。 */
    public String embeddingText(String title, Chunk chunk) {
        return budget.prefix(title, 32) + "\n" + budget.prefix(chunk.section(), 64) + "\n" + chunk.content();
    }

    /** 保留常用 ATX/单行 Setext 章节；代码围栏内的井号是正文，不能误当章节。 */
    private List<Section> sections(List<Line> lines, int length) {
        List<Section> result = new ArrayList<>();
        String[] headings = new String[6];
        int start = 0;
        String path = "", fence = null;
        boolean body = false;
        for (int index = 0; index < lines.size(); index++) {
            Line line = lines.get(index);
            var marker = FENCE.matcher(line.text());
            if (fence != null) {
                if (marker.matches() && marker.group(1).charAt(0) == fence.charAt(0)
                        && marker.group(1).length() >= fence.length() && marker.group(2).isBlank()) fence = null;
                else if (!line.text().isBlank()) body = true;
                continue;
            }
            if (marker.matches() && (marker.group(1).charAt(0) != 96 || marker.group(2).indexOf(96) < 0)) {
                fence = marker.group(1); continue;
            }
            var atx = HEADING.matcher(line.text());
            int level = 0;
            String heading = "";
            if (atx.matches()) {
                level = atx.group(1).length();
                heading = Objects.toString(atx.group(2), "").replaceFirst("[ \\t]+#+[ \\t]*$", "").trim();
            } else if (!line.text().isBlank() && index + 1 < lines.size()) {
                var underline = SETEXT.matcher(lines.get(index + 1).text());
                if (underline.matches()) { level = underline.group(1).charAt(0) == '=' ? 1 : 2; heading = line.text().trim(); index++; }
            }
            if (level > 0) {
                if (heading.length() > 128) throw new IllegalArgumentException("Markdown 章节标题超过长度限制");
                result.add(new Section(start, line.start(), path, body));
                headings[level - 1] = heading;
                Arrays.fill(headings, level, headings.length, null);
                path = String.join(" > ", Arrays.stream(headings).filter(value -> value != null && !value.isBlank()).toList());
                start = line.start(); body = false;
            } else if (!line.text().isBlank()) body = true;
        }
        result.add(new Section(start, length, path, body));
        return result;
    }

    private List<Line> lines(String text) {
        List<Line> lines = new ArrayList<>();
        int offset = 0;
        while (offset <= text.length()) {
            int newline = text.indexOf('\n', offset);
            int end = newline < 0 ? text.length() : newline;
            lines.add(new Line(offset, text.substring(offset, end)));
            if (newline < 0) break;
            offset = newline + 1;
        }
        return lines;
    }
    private int lineAt(List<Integer> starts, int offset) {
        int index = Collections.binarySearch(starts, offset);
        return index >= 0 ? index + 1 : -index - 1;
    }
    private int preferredEnd(String window) {
        int paragraph = window.lastIndexOf("\n\n");
        if (paragraph >= window.length() * 3 / 5) return paragraph + 2;
        for (int index = window.length() - 1; index >= window.length() * 3 / 5; index--)
            if ("。！？；.!?;\n".indexOf(window.charAt(index)) >= 0) return index + 1;
        return window.length();
    }
    /** 短片段不强行重叠；长片段在码点边界选择有限尾部，始终保证游标推进。 */
    private int overlapStart(String text, int start, int end) {
        int tokens = properties.getOverlapTokens();
        if (tokens == 0 || budget.count(text.substring(start, end)) <= tokens * 2) return end;
        String window = text.substring(start, end);
        int low = 1, high = window.codePointCount(0, window.length());
        while (low < high) {
            int mid = low + (high - low) / 2;
            if (budget.count(window.substring(window.offsetByCodePoints(0, mid))) <= tokens) high = mid;
            else low = mid + 1;
        }
        return start + window.offsetByCodePoints(0, low);
    }
}
