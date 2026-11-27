package com.ai.analyzer.project;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.io.IOException;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * JSON 落盘工具：先写临时文件再原子替换，避免崩溃/断电留下半截文件；损坏的文件改名保留而不是静默覆盖。
 */
public final class JsonFiles {
    public static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    private JsonFiles() {
    }

    /** @throws IOException 读取失败或内容不是合法 JSON；内容为 null 也视为损坏 */
    public static <T> T read(Path file, Type type) throws IOException {
        T value;
        try {
            value = GSON.fromJson(Files.readString(file, StandardCharsets.UTF_8), type);
        } catch (RuntimeException e) {
            throw new IOException("JSON 解析失败: " + file + " - " + e.getMessage(), e);
        }
        if (value == null) throw new IOException("文件为空: " + file);
        return value;
    }

    public static void write(Path file, Object value) throws IOException {
        Files.createDirectories(file.getParent());
        Path tmp = Files.createTempFile(file.getParent(), file.getFileName().toString(), ".tmp");
        try {
            Files.writeString(tmp, GSON.toJson(value), StandardCharsets.UTF_8);
            try {
                Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /** 把损坏的文件改名为 {@code *.corrupt-时间戳}。 */
    public static void quarantine(Path file) {
        try {
            Files.move(file, file.resolveSibling(file.getFileName() + ".corrupt-" + System.currentTimeMillis()));
        } catch (IOException ignored) {
            // 改名失败时保持原样
        }
    }
}
