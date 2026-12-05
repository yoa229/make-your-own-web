package com.loom.common.workspace;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * 数据目录的单实例文件锁。
 * <p>
 * 业务记录已经在 MySQL 里（并发由数据库事务保证），但<b>站点工作区与 Git 版本库仍是磁盘上的文件</b>：
 * 两个实例同时对同一个站点目录跑 AI、提交 git，会互相踩踏。所以启动时必须先拿到这把锁。
 * <p>
 * 它保护的是「这个数据目录」，不是「这张数据库表」—— 多实例部署时应当给每个实例分配独立的数据目录，
 * 或者改用对象存储 + 分布式锁。
 * <p>
 * 用 try-catch 包住 {@link AutoCloseable#close()} 场景，建议作为 Spring Bean 的
 * {@code initMethod} / {@code destroyMethod}，或直接在启动类里 try-with-resources。
 */
public final class StoreLock implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(StoreLock.class);

    private final FileChannel channel;
    private final FileLock lock;
    private final Path lockFile;

    private StoreLock(FileChannel channel, FileLock lock, Path lockFile) {
        this.channel = channel;
        this.lock = lock;
        this.lockFile = lockFile;
    }

    /**
     * 取得数据目录的独占锁。已有实例持锁时抛 {@link IllegalStateException}。
     */
    public static StoreLock acquire(Path dataRoot) {
        try {
            Files.createDirectories(dataRoot);
            Path lockFile = dataRoot.resolve(".lock");
            FileChannel channel = FileChannel.open(lockFile,
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            FileLock lock;
            try {
                lock = channel.tryLock();
            } catch (OverlappingFileLockException e) {
                channel.close();
                throw new IllegalStateException(
                        "数据目录已被本进程内的另一个实例占用: " + dataRoot, e);
            }
            if (lock == null) {
                channel.close();
                throw new IllegalStateException(
                        "另一个 Loom 实例正在使用该数据目录，请先停止它: " + dataRoot);
            }
            log.info("[store] 已锁定数据目录 {}", dataRoot);
            return new StoreLock(channel, lock, lockFile);
        } catch (IOException e) {
            throw new IllegalStateException("无法创建数据目录或锁文件: " + dataRoot, e);
        }
    }

    public Path lockFile() {
        return lockFile;
    }

    @Override
    public void close() {
        try {
            if (lock != null && lock.isValid()) {
                lock.release();
            }
        } catch (IOException e) {
            log.warn("[store] 释放文件锁失败: {}", e.getMessage());
        }
        try {
            channel.close();
        } catch (IOException e) {
            log.warn("[store] 关闭锁文件通道失败: {}", e.getMessage());
        }
        log.info("[store] 已释放数据目录锁");
    }
}
