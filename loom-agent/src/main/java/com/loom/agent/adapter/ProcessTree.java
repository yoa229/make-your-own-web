package com.loom.agent.adapter;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.TimeUnit;

/**
 * 结束一个 harness 进程，<b>连同它的子进程</b>。
 *
 * <p>为什么不能只 {@code process.destroy()}：{@code claude.cmd} / {@code dsh.cmd} 是
 * {@code cmd.exe} 的壳，真正的 node 进程是它的子进程。只杀壳的话，
 * node 会变成孤儿继续跑 —— 站点的文件可能被一个"已经超时"的运行继续改写。
 *
 * <p>所以：先 {@linkplain ProcessHandle#descendants() 收集整棵树}（先子后父，避免杀了父之后
 * 子进程被重新挂到 init 上而找不到），再 {@code destroyForcibly}，最后等一小会儿确认它真的没了。
 */
final class ProcessTree {

    private static final Logger log = LoggerFactory.getLogger(ProcessTree.class);

    private static final long GRACE_SECONDS = 5;

    private ProcessTree() {
    }

    /**
     * 强杀整棵进程树。
     *
     * @return 调用之后进程是否确实已经结束（超时未结束返回 false）
     */
    static boolean kill(Process process) {
        if (process == null) {
            return true;
        }
        // 先抓快照：父进程一死，descendants() 就查不到那些孤儿了
        var descendants = process.descendants().toList();
        for (ProcessHandle child : descendants) {
            child.destroyForcibly();
        }
        process.destroyForcibly();
        try {
            if (!process.waitFor(GRACE_SECONDS, TimeUnit.SECONDS)) {
                log.warn("[agent] harness 进程 {} 在 {}s 内没有结束", process.pid(), GRACE_SECONDS);
                return false;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return !process.isAlive();
        }
        // 子进程也确认一下（它们不被 waitFor 覆盖）
        for (ProcessHandle child : descendants) {
            if (child.isAlive()) {
                child.destroyForcibly();
            }
        }
        return !process.isAlive();
    }
}
