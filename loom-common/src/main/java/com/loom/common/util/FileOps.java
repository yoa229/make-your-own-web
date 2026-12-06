package com.loom.common.util;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileSystems;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Comparator;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;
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

    /**
     * 普通文件的目标权限：{@code rw-r--r--}。
     *
     * <p><b>为什么必须显式设</b>：{@link Files#copy} 在 POSIX 上是用<b>源文件的 mode</b>
     * 去 {@code open()} 目标文件的（Java 文档里只写"不复制属性"，实际实现会带上权限位）。
     * 而 AI harness 写出来的文件常常是 {@code 0600} —— 于是发布产物也是 {@code 0600}，
     * <b>nginx 以另一个用户（容器里是 www-data）运行时读不了，线上表现就是 403 Forbidden</b>，
     * 而且发布记录一切正常、预览也正常（预览由后端自己读，同一个 uid），极难定位。
     * 线上真踩过：{@code -rw------- index.html} + nginx 403。
     */
    private static final Set<PosixFilePermission> FILE_PERMISSIONS =
            PosixFilePermissions.fromString("rw-r--r--");

    /** 目录的目标权限：{@code rwxr-xr-x}（要有 x 才能进去读） */
    private static final Set<PosixFilePermission> DIRECTORY_PERMISSIONS =
            PosixFilePermissions.fromString("rwxr-xr-x");

    /** 文件系统是否支持 POSIX 权限（Windows 上不支持，跳过归一化） */
    private static final boolean POSIX =
            FileSystems.getDefault().supportedFileAttributeViews().contains("posix");

    private FileOps() {
    }

    /**
     * 把权限归一化成"发布产物该有的样子"：文件 0644、目录 0755。
     *
     * <p>非 POSIX 文件系统（Windows 开发机）上是空操作。设失败直接抛 ——
     * 一个 chmod 都失败的目录，发布出去一定是 nginx 读不了的坏产物，
     * 与其静默成功不如当场失败。
     */
    private static void makeReadable(Path path, boolean directory) {
        if (!POSIX) {
            return;
        }
        try {
            Files.setPosixFilePermissions(path, directory ? DIRECTORY_PERMISSIONS : FILE_PERMISSIONS);
        } catch (IOException e) {
            throw new UncheckedIOException("设置发布产物权限失败: " + path, e);
        }
    }

    /**
     * 建目录（已存在就跳过）并把它归一化成 0755，返回它自己。
     *
     * <p><b>为什么不能只靠 {@link #copyTree} 归一化</b>：{@code copyTree} 管的是
     * "复制出来的那些东西"，而发布目录<b>本身</b>（{@code {data}/deploy}、
     * {@code {data}/deploy/s}）是 {@code WorkspaceStore} 用 {@code Files.createDirectories}
     * 建的 —— 权限完全取决于进程 umask。容器里有人把 umask 设成 {@code 077}，
     * 这两层就是 {@code 0700}：nginx（另一个 uid）连进都进不去，
     * <b>那一片站点会一起 403</b>，而且和"某个文件读不了"的现场长得一模一样。
     *
     * <p>幂等：每次访问发布根都调一次，成本是一次 {@code chmod}，
     * 换来的是"权限不取决于启动姿势"。
     *
     * @return 归一化后的目录（就是入参本身）
     */
    public static Path ensureReadableDirectory(Path directory) {
        Objects.requireNonNull(directory, "directory");
        try {
            Files.createDirectories(directory);
        } catch (IOException e) {
            throw new UncheckedIOException("创建目录失败: " + directory, e);
        }
        makeReadable(directory, true);
        return directory;
    }

    /** 递归复制目录（源必须存在） */
    public static void copyTree(Path source, Path target) {
        copyTree(source, target, path -> true);
    }

    /**
     * 递归复制目录，并按 {@code include} 过滤（源必须存在）。
     *
     * <p>{@code include} 收到的是<b>相对 {@code source} 的路径</b>，对目录与文件各调用一次：
     * 目录返回 {@code false} 时<b>整棵子树被剪掉</b>（不是"复制完再删"）——
     * 发布时跳过 {@code .npm-cache} 这类动辄上万文件的目录，靠的就是这一点。
     *
     * <p>只复制普通文件（与 {@link #copyTree(Path, Path)} 一致：符号链接、设备文件不进来）。
     *
     * @return 实际复制了多少个文件（目录不算）
     */
    public static int copyTree(Path source, Path target, Predicate<Path> include) {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(target, "target");
        Predicate<Path> filter = include == null ? path -> true : include;
        int[] copied = {0};
        try {
            Files.walkFileTree(source, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs)
                        throws IOException {
                    Path relative = source.relativize(dir);
                    // 相对路径为空 = source 自身：它一定要建出来（哪怕一个文件都不复制）
                    if (!relative.toString().isEmpty() && !filter.test(relative)) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    Path created = target.resolve(relative.toString());
                    Files.createDirectories(created);
                    // createDirectories 用的是 umask 默认值，这里统一归一化（见 makeReadable 的注释）
                    makeReadable(created, true);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    Path relative = source.relativize(file);
                    if (!filter.test(relative) || !Files.isRegularFile(file)) {
                        return FileVisitResult.CONTINUE;
                    }
                    Path destination = target.resolve(relative.toString());
                    Files.createDirectories(destination.getParent());
                    Files.copy(file, destination, StandardCopyOption.REPLACE_EXISTING);
                    // ★ 复制会带上源文件的 0600，这里必须归一化，否则 nginx 403（见 makeReadable）
                    makeReadable(destination, false);
                    copied[0]++;
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            throw new UncheckedIOException("复制目录失败: " + source + " -> " + target, e);
        }
        return copied[0];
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
