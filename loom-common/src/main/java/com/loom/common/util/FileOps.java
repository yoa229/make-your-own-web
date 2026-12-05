package com.loom.common.util;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import java.util.stream.Stream;

/**
 * 目录级文件操作：复制、删除、原子置换。
 * <p>
 * 站点发布必须以"整目录替换"的语义完成 —— 用户在任何时刻访问到的都是
 * 一个完整的旧版本或一个完整的新版本，不存在半新半旧的中间状态。
 *
 * <p>这里刻意<b>不</b>提供"统计目录文件数 / 字节数"之类的工具方法：
 * 真的需要时应当由调用方在自己的业务语义里算（例如产物校验要跳过隐藏文件与符号链接），
 * 一个通用的 {@code countFiles} 很容易被误用成"看起来对"的校验。
 */
public final class FileOps {

    private FileOps() {
    }

    /** 递归复制目录（源必须存在） */
    public static void copyTree(Path source, Path target) {
        try (Stream<Path> walk = Files.walk(source)) {
            walk.forEach(path -> {
                try {
                    Path destination = target.resolve(source.relativize(path).toString());
                    if (Files.isDirectory(path)) {
                        Files.createDirectories(destination);
                    } else if (Files.isRegularFile(path)) {
                        Files.createDirectories(destination.getParent());
                        Files.copy(path, destination, StandardCopyOption.REPLACE_EXISTING);
                    }
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        } catch (IOException e) {
            throw new UncheckedIOException("复制目录失败: " + source + " -> " + target, e);
        }
    }

    /** 递归删除；路径不存在时静默返回 */
    public static void deleteTree(Path root) {
        if (root == null || !Files.exists(root)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(root)) {
            walk.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        } catch (IOException e) {
            throw new UncheckedIOException("删除目录失败: " + root, e);
        }
    }

    /**
     * 把已经准备好的 {@code staging} 目录换成 {@code target}。
     * <p>
     * 同卷内的目录 rename 是原子操作，所以外部读者只会看到旧目录或新目录。
     *
     * @return 被替换掉的旧目录是否已清理成功
     */
    public static boolean swapDirectory(Path staging, Path target) {
        Path parent = target.getParent();
        Path backup = parent.resolve(target.getFileName() + ".old-" + System.nanoTime());
        boolean hadTarget = Files.exists(target);
        try {
            if (hadTarget) {
                Files.move(target, backup, StandardCopyOption.ATOMIC_MOVE);
            }
            Files.move(staging, target, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            throw new UncheckedIOException("文件系统不支持原子移动，无法安全发布: " + target, e);
        } catch (IOException e) {
            // 回滚：把旧目录放回去，避免站点凭空消失
            if (hadTarget && Files.exists(backup) && !Files.exists(target)) {
                try {
                    Files.move(backup, target, StandardCopyOption.ATOMIC_MOVE);
                } catch (IOException ignored) {
                    // 已经尽力
                }
            }
            throw new UncheckedIOException("替换目录失败: " + target, e);
        }
        if (hadTarget) {
            deleteTree(backup);
        }
        return true;
    }

}
