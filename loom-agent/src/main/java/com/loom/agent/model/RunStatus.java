package com.loom.agent.model;

/** 会话的运行状态。同一会话同一时间只允许一个运行。 */
public enum RunStatus {

    /** 空闲，可以开始新的一轮 */
    IDLE,

    /** 正在运行 */
    RUNNING,

    /** 上一轮正常结束 */
    DONE,

    /** 上一轮失败或被取消 */
    ERROR
}
