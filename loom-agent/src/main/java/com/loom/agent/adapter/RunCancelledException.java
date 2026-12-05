package com.loom.agent.adapter;

/** 运行被取消时抛出，用于从适配器内部快速跳出。 */
public class RunCancelledException extends RuntimeException {

    public RunCancelledException() {
        super("运行已取消");
    }
}
