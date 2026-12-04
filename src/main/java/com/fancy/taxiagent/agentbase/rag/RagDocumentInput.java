/** 上传输入边界：校验 TXT/Markdown 文件名、真实字节量和 UTF-8，保留原文件并规范化检索用换行。 */
package com.fancy.taxiagent.agentbase.rag;

import com.fancy.taxiagent.config.RagProperties;
import org.springframework.web.multipart.MultipartFile;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.*;
import java.security.*;
import java.util.*;

public final class RagDocumentInput {
    private RagDocumentInput() {}
    public record Upload(String fileName, String title, byte[] original, String text, String contentHash,
            String uploadKey, int lineCount, int textChars) {}

    /** 不使用客户端路径或 URL；同文件、标题与原文形成稳定上传身份，重复提交不重复创建任务。 */
    public static Upload read(MultipartFile file, String title, RagProperties properties) {
        if (file == null || file.getSize() < 1 || file.getSize() > properties.getMaxFileBytes())
            throw new IllegalArgumentException("文件不能为空且不能超过上传大小限制");
        String name = file.getOriginalFilename();
        if (name == null || name.isBlank() || name.length() > 128 || name.contains("/") || name.contains("\\")
                || name.contains("..") || name.startsWith(".") || !StandardCharsets.UTF_8.newEncoder().canEncode(name)
                || name.codePoints().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException("上传文件名格式非法");
        String lower = name.toLowerCase(Locale.ROOT);
        if (!lower.endsWith(".txt") && !lower.endsWith(".md")) throw new IllegalArgumentException("只支持 TXT 和 Markdown 文件");
        String actualTitle = title == null || title.isBlank() ? name.substring(0, name.lastIndexOf('.')) : title.trim();
        if (actualTitle.isBlank() || actualTitle.length() > 128 || !StandardCharsets.UTF_8.newEncoder().canEncode(actualTitle)
                || actualTitle.codePoints().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException("文档标题不能为空或超过 128 字符");
        byte[] original;
        try (var input = file.getInputStream()) { original = input.readNBytes(properties.getMaxFileBytes() + 1); }
        catch (IOException failure) { throw new IllegalArgumentException("上传文件读取失败，请重新上传"); }
        if (original.length > properties.getMaxFileBytes() || original.length != file.getSize())
            throw new IllegalArgumentException("上传文件真实大小与声明不一致或超出限制");
        String text = decode(original, properties);
        String hash = sha256(original);
        String key = sha256((hash + "\n" + name + "\n" + actualTitle).getBytes(StandardCharsets.UTF_8));
        int lines = 1;
        for (int index = 0; index < text.length(); index++) if (text.charAt(index) == '\n') lines++;
        return new Upload(name, actualTitle, original, text, hash, key, lines, text.codePointCount(0, text.length()));
    }

    /** 原始字节不变；索引正文移除 UTF-8 BOM 并统一 CRLF/CR，行号仍可对应源文件。 */
    public static String decode(byte[] data, RagProperties properties) {
        if (data == null || data.length == 0 || data.length > properties.getMaxFileBytes())
            throw new IllegalArgumentException("原始文档大小非法");
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(data)).toString();
        } catch (CharacterCodingException invalid) { throw new IllegalArgumentException("文件必须使用 UTF-8 编码"); }
        if (text.startsWith("\uFEFF")) text = text.substring(1);
        text = text.replace("\r\n", "\n").replace('\r', '\n');
        if (text.isBlank() || text.codePointCount(0, text.length()) > properties.getMaxTextChars()
                || text.codePoints().anyMatch(point -> Character.isISOControl(point) && point != '\n' && point != '\t'))
            throw new IllegalArgumentException("文档正文为空、超过长度限制或包含二进制控制字符");
        return text;
    }

    /** 原文件与上传身份使用稳定摘要，内容不同不会复用已保存的原文任务。 */
    public static String sha256(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException("SHA-256 不可用", impossible); }
    }
}
