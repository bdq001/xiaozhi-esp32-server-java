package com.xiaozhi.music.service;

import com.xiaozhi.common.config.RuntimePathConfig;
import com.xiaozhi.common.exception.OperationFailedException;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

/**
 * 本地音乐目录的文件操作：mp3、lrc 歌词与 playlist.txt 的上传校验与落盘，以及删除、歌单读写。
 * 所有外部传入的文件名都只取最后一段并校验仍在音乐目录内。
 */
@Service
public class MusicFileService {

    public static final long MAX_BYTES = 50L * 1024 * 1024;

    /** 歌词与歌单这类纯文本文件的上限 */
    public static final long MAX_TEXT_BYTES = 256L * 1024;

    public static final String PLAYLIST = "playlist.txt";

    private static final String MP3_SUFFIX = ".mp3";
    private static final String LRC_SUFFIX = ".lrc";

    private final RuntimePathConfig runtimePathConfig;

    public MusicFileService(RuntimePathConfig runtimePathConfig) {
        this.runtimePathConfig = runtimePathConfig;
    }

    /**
     * @param originalName 客户端给的文件名，只取最后一段
     * @return 存下的文件名
     * @throws IllegalArgumentException 文件名、类型或大小不合规
     */
    public String save(String originalName, byte[] content) {
        String name = baseName(originalName);
        if (!StringUtils.hasText(name)) {
            throw new IllegalArgumentException("文件名无效");
        }
        if (content == null || content.length == 0) {
            throw new IllegalArgumentException("上传文件不能为空");
        }
        String lower = name.toLowerCase();
        if (PLAYLIST.equals(lower)) {
            validateText(content, "歌单");
        } else if (lower.endsWith(LRC_SUFFIX)) {
            validateText(content, "歌词");
        } else if (lower.endsWith(MP3_SUFFIX)) {
            if (content.length > MAX_BYTES) {
                throw new IllegalArgumentException("文件大小超过限制，最大允许：" + MAX_BYTES / 1024 / 1024 + "MB");
            }
            if (!isMp3(content)) {
                throw new IllegalArgumentException("文件内容不是 mp3");
            }
        } else {
            throw new IllegalArgumentException("仅支持 .mp3、.lrc 或 playlist.txt");
        }
        Path target = resolveInMusicDir(name);
        try {
            Files.createDirectories(target.getParent());
            Files.write(target, content);
        } catch (IOException e) {
            throw new OperationFailedException("上传失败，请稍后重试", e);
        }
        return name;
    }

    /** 给已有歌曲上传/替换歌词，songFileName 为 mp3 文件名，歌词落到同名 .lrc */
    public String saveLyric(String songFileName, byte[] content) {
        String songName = baseName(songFileName);
        if (!StringUtils.hasText(songName) || !songName.toLowerCase().endsWith(MP3_SUFFIX)) {
            throw new IllegalArgumentException("歌曲文件名无效");
        }
        if (content == null || content.length == 0) {
            throw new IllegalArgumentException("歌词文件不能为空");
        }
        validateText(content, "歌词");
        Path songPath = resolveInMusicDir(songName);
        if (!Files.isRegularFile(songPath)) {
            throw new IllegalArgumentException("歌曲不存在");
        }
        String lyricName = lyricNameOf(songName);
        Path target = resolveInMusicDir(lyricName);
        try {
            Files.createDirectories(target.getParent());
            Files.write(target, content);
        } catch (IOException e) {
            throw new OperationFailedException("歌词保存失败，请稍后重试", e);
        }
        return lyricName;
    }

    /**
     * 删除一首歌及其同名歌词，并从歌单里移除。
     *
     * @return 是否删除了文件
     */
    public boolean delete(String name) {
        String fileName = baseName(name);
        if (!StringUtils.hasText(fileName) || !fileName.toLowerCase().endsWith(MP3_SUFFIX)) {
            throw new IllegalArgumentException("文件名无效");
        }
        Path mp3 = resolveInMusicDir(fileName);
        Path lrc = resolveInMusicDir(lyricNameOf(fileName));
        boolean deleted = false;
        try {
            deleted = Files.deleteIfExists(mp3);
            Files.deleteIfExists(lrc);
        } catch (IOException e) {
            throw new OperationFailedException("删除失败，请稍后重试", e);
        }
        List<String> playlist = readPlaylistLines();
        if (playlist.removeIf(line -> normalizePlaylistName(line).equalsIgnoreCase(fileName))) {
            writePlaylist(playlist);
        }
        return deleted;
    }

    /** 读取歌单原始行（去空白、跳过空行与 # 注释），不做文件存在性过滤 */
    public List<String> readPlaylistLines() {
        Path playlist = resolveInMusicDir(PLAYLIST);
        if (!Files.isRegularFile(playlist)) {
            return new ArrayList<>();
        }
        try {
            String text = Files.readString(playlist, StandardCharsets.UTF_8);
            List<String> lines = new ArrayList<>();
            for (String line : text.split("\\R")) {
                String trimmed = line.strip();
                if (!trimmed.isEmpty() && !trimmed.startsWith("#")) {
                    lines.add(trimmed);
                }
            }
            return lines;
        } catch (IOException e) {
            return new ArrayList<>();
        }
    }

    /** 写入歌单；调用方负责把文件名规整为存在的 .mp3 */
    public void writePlaylist(List<String> fileNames) {
        String content = fileNames == null || fileNames.isEmpty() ? "" : String.join("\n", fileNames) + "\n";
        Path playlist = resolveInMusicDir(PLAYLIST);
        try {
            Files.createDirectories(playlist.getParent());
            Files.writeString(playlist, content, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new OperationFailedException("歌单保存失败，请稍后重试", e);
        }
    }

    /** 把歌单里的一行规整成 .mp3 文件名（可省略扩展名） */
    public static String normalizePlaylistName(String line) {
        String name = baseName(line);
        if (!StringUtils.hasText(name)) {
            return "";
        }
        return name.toLowerCase().endsWith(MP3_SUFFIX) ? name : name + MP3_SUFFIX;
    }

    /** 歌曲文件对应的歌词文件名 */
    public static String lyricNameOf(String mp3FileName) {
        int dot = mp3FileName.lastIndexOf('.');
        String base = dot > 0 ? mp3FileName.substring(0, dot) : mp3FileName;
        return base + LRC_SUFFIX;
    }

    /** 解析到音乐目录下的安全路径（不要求存在） */
    public Path resolveInMusicDir(String name) {
        Path dir = runtimePathConfig.resolveMusicDir();
        Path target = dir.resolve(name).normalize();
        if (!target.startsWith(dir)) {
            throw new IllegalArgumentException("非法文件名");
        }
        return target;
    }

    /** 文件头判断：ID3 标签开头，或直接是 MPEG 帧同步字 */
    public static boolean isMp3(byte[] content) {
        if (content == null) {
            return false;
        }
        if (content.length >= 3 && content[0] == 'I' && content[1] == 'D' && content[2] == '3') {
            return true;
        }
        return content.length >= 2 && (content[0] & 0xFF) == 0xFF && (content[1] & 0xE0) == 0xE0;
    }

    /** 歌词/歌单：限制大小、必须是合法 UTF-8 文本、不含 NUL */
    private static void validateText(byte[] content, String label) {
        if (content.length > MAX_TEXT_BYTES) {
            throw new IllegalArgumentException(label + "文件过大，最大允许：" + MAX_TEXT_BYTES / 1024 + "KB");
        }
        for (byte b : content) {
            if (b == 0) {
                throw new IllegalArgumentException(label + "文件格式不正确");
            }
        }
        try {
            StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(content));
        } catch (CharacterCodingException e) {
            throw new IllegalArgumentException(label + "文件必须是 UTF-8 文本");
        }
    }

    public static String baseName(String originalName) {
        if (!StringUtils.hasText(originalName)) {
            return null;
        }
        Path fileName = Paths.get(originalName.replace('\\', '/')).getFileName();
        return fileName == null ? null : fileName.toString();
    }
}
