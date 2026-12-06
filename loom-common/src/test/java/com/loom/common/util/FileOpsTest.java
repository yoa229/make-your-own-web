package com.loom.common.util;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 发布产物权限归一化 —— <b>线上 403 事故的回归测试</b>。
 *
 * <h3>事故现场（容器里真实发生的）</h3>
 * <pre>
 * -rw------- 1 loom loom 20440 app.js       ← 0600，nginx（uid 101）读不了 → 403
 * -rw------- 1 loom loom 18769 index.html   ← 0600
 * drwxr-xr-x 3 loom loom  4096 _ref        ← 目录反而是 755
 * </pre>
 * harness（{@code dsh}）写文件用 {@code 0600}；{@link Files#copy} 在 POSIX 上是用
 * <b>源文件的 mode</b> 去 {@code open()} 目标的，于是产物也成了 {@code 0600}。
 * 发布记录一切正常、预览也正常（后端与 harness 同 uid），只有 nginx 之外的人看到 403。
 *
 * <h3>为什么断言要用 {@code getPosixFilePermissions} 读回来</h3>
 * 只看 "copyTree 返回了 2" 完全没有意义 —— 权限位是 {@code Files.setPosixFilePermissions}
 * 写下去、{@code FileStore} 真实持有的一份状态，只有读回来才是"nginx 会看到的东西"。
 *
 * <h3>Windows 上这些用例会被跳过</h3>
 * NTFS 的 {@code supportedFileAttributeViews()} 里没有 {@code posix}，权限位根本不存在，
 * {@link FileOps} 走的是"空操作"分支。所以带权限断言的用例用
 * {@link Assumptions#assumeTrue} 跳过；只验复制语义的用例在两边都跑。
 */
class FileOpsTest {

    /** 与 {@link FileOps} 内部同一个判据：没有 posix 视图就代表"这台机器没有权限位" */
    private static final boolean POSIX = FileSystems.getDefault()
            .supportedFileAttributeViews().contains("posix");

    /** 发布产物的目标权限：文件 {@code rw-r--r--} */
    private static final Set<PosixFilePermission> FILE_644 =
            PosixFilePermissions.fromString("rw-r--r--");

    /** 发布产物的目标权限：目录 {@code rwxr-xr-x}（没有 x 就进不去） */
    private static final Set<PosixFilePermission> DIR_755 =
            PosixFilePermissions.fromString("rwxr-xr-x");

    @TempDir
    Path root;

    @Test
    @DisplayName("★ 0600 文件 + 0700 目录复制后是 644 / 755：nginx 才读得懂（线上 403 的根因）")
    void copyTreeNormalizesFileAndDirectoryPermissions() throws IOException {
        Assumptions.assumeTrue(POSIX, "非 POSIX 文件系统（Windows 开发机）没有权限位，跳过");

        Path source = Files.createDirectories(root.resolve("public"));
        Path assets = Files.createDirectories(source.resolve("assets"));
        Path index = Files.writeString(source.resolve("index.html"), "<html>v1</html>");
        Path app = Files.writeString(assets.resolve("app.js"), "console.log(1)");
        // harness 真实写出来的样子：目录 0700、文件 0600
        chmod(source, "rwx------");
        chmod(assets, "rwx------");
        chmod(index, "rw-------");
        chmod(app, "rw-------");

        Path target = root.resolve("deploy").resolve("my-site");
        int copied = FileOps.copyTree(source, target, path -> true);

        assertThat(copied).isEqualTo(2);
        // ★ 从文件系统读回来断言，而不是相信"我们设过"
        assertThat(permissions(target)).as("目标根目录").isEqualTo(DIR_755);
        assertThat(permissions(target.resolve("assets"))).as("子目录").isEqualTo(DIR_755);
        assertThat(permissions(target.resolve("index.html"))).as("index.html").isEqualTo(FILE_644);
        assertThat(permissions(target.resolve("assets").resolve("app.js"))).as("深层文件").isEqualTo(FILE_644);
        // 内容没被"归一化"顺手弄坏
        assertThat(Files.readString(target.resolve("index.html"))).isEqualTo("<html>v1</html>");
        assertThat(Files.readString(target.resolve("assets").resolve("app.js"))).isEqualTo("console.log(1)");
    }

    @Test
    @DisplayName("★ include 剪掉的目录不留残骸：产物里没有 .npm-cache / node_modules，也没有 700 的目录")
    void filteredOutDirectoriesLeaveNoRemnant() throws IOException {
        Assumptions.assumeTrue(POSIX, "非 POSIX 文件系统（Windows 开发机）没有权限位，跳过");

        Path source = Files.createDirectories(root.resolve("public"));
        Path npmCache = Files.createDirectories(source.resolve(".npm-cache"));
        Path module = Files.createDirectories(source.resolve("img").resolve("node_modules").resolve("x"));
        Path img = Files.write(source.resolve("img").resolve("logo.png"), new byte[]{1, 2, 3});
        Path index = Files.writeString(source.resolve("index.html"), "<html>v1</html>");
        Path cached = Files.writeString(npmCache.resolve("content-v2"), "cache");
        Path moduleJs = Files.writeString(module.resolve("index.js"), "x");
        // 被剪掉的子树刻意做成 0700 / 0600：一旦"先复制再删"漏了，产物里就会留下 700 残骸
        chmod(source, "rwx------");
        chmod(npmCache, "rwx------");
        chmod(module, "rwx------");
        chmod(index, "rw-------");
        chmod(cached, "rw-------");
        chmod(moduleJs, "rw-------");
        chmod(img, "rw-------");

        Predicate<Path> include = relative -> {
            for (Path segment : relative) {
                String name = segment.toString();
                if (name.equals(".npm-cache") || name.equals("node_modules")) {
                    return false;
                }
            }
            return true;
        };

        Path target = root.resolve("deploy").resolve("my-site");
        int copied = FileOps.copyTree(source, target, include);

        assertThat(copied).isEqualTo(2); // index.html + img/logo.png
        // 整棵被剪掉的子树压根不该被建出来（不是"建了再删"）
        assertThat(target.resolve(".npm-cache")).doesNotExist();
        assertThat(target.resolve("img").resolve("node_modules")).doesNotExist();
        // 产物里每一样都必须是归一化后的权限，没有 700 的目录 / 600 的文件
        try (Stream<Path> walk = Files.walk(target)) {
            for (Path path : walk.toList()) {
                if (path.equals(target)) {
                    continue;
                }
                assertThat(permissions(path))
                        .as("残留权限: %s", root.relativize(path))
                        .isEqualTo(Files.isDirectory(path) ? DIR_755 : FILE_644);
            }
        }
        assertThat(permissions(target)).as("目标根目录").isEqualTo(DIR_755);
    }

    @Test
    @DisplayName("★ 发布根目录 deploy/ 与 deploy/s/ 被归一化成 755（umask 077 也不会让 nginx 进不去）")
    void ensureReadableDirectoryNormalizesPublishRoots() throws IOException {
        Assumptions.assumeTrue(POSIX, "非 POSIX 文件系统（Windows 开发机）没有权限位，跳过");

        Path deploy = Files.createDirectories(root.resolve("data").resolve("deploy"));
        Path sites = Files.createDirectories(deploy.resolve("s"));
        // 模拟 umask=077 的进程：WorkspaceStore 以前就是这么把两层建成 0700 的
        chmod(deploy, "rwx------");
        chmod(sites, "rwx------");

        // 与 WorkspaceStore.deployRoot() 完全相同的两步
        assertThat(FileOps.ensureReadableDirectory(deploy)).isEqualTo(deploy);
        assertThat(FileOps.ensureReadableDirectory(sites)).isEqualTo(sites);

        assertThat(permissions(deploy)).as("deploy/").isEqualTo(DIR_755);
        assertThat(permissions(sites)).as("deploy/s/").isEqualTo(DIR_755);
    }

    @Test
    @DisplayName("非 POSIX（Windows）上照样复制：权限归一化是空操作，不能把功能搞坏")
    void copyTreeWorksOnNonPosixFileSystems() throws IOException {
        // 刻意不 assume：这条在 Windows 开发机上也要跑，保证 makeReadable 的空操作分支正常
        Path source = Files.createDirectories(root.resolve("public"));
        Files.createDirectories(source.resolve("assets"));
        Files.writeString(source.resolve("index.html"), "<html>v1</html>");
        Files.writeString(source.resolve("assets").resolve("app.js"), "console.log(1)");

        Path target = root.resolve("deploy").resolve("my-site");
        // 两参数的 copyTree 是 void（无过滤），这里用三参数版顺便数一下复制了几个
        int copied = FileOps.copyTree(source, target, path -> true);

        assertThat(copied).isEqualTo(2);
        assertThat(Files.readString(target.resolve("index.html"))).isEqualTo("<html>v1</html>");
        assertThat(Files.readString(target.resolve("assets").resolve("app.js"))).isEqualTo("console.log(1)");
        // 目录不存在时应当被建出来（复制语义本身不受权限逻辑影响）
        assertThat(Files.isDirectory(FileOps.ensureReadableDirectory(root.resolve("data").resolve("deploy"))))
                .isTrue();
    }

    private static void chmod(Path path, String permissions) throws IOException {
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(permissions));
    }

    private static Set<PosixFilePermission> permissions(Path path) throws IOException {
        return Files.getPosixFilePermissions(path);
    }
}
