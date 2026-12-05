package com.loom.agent.model;

/**
 * 一次工具调用的可视化记录。作为 {@link ChatMessage#getEvents()} 的元素内嵌在消息里，
 * 不单独落地。
 *
 * @param id       事件 ID
 * @param kind     read / write / run / check
 * @param title    标题
 * @param detail   细节描述
 * @param status   running / done / failed
 * @param duration 耗时（毫秒）
 */
public record ToolEvent(
        String id,
        String kind,
        String title,
        String detail,
        String status,
        int duration
) {
    public static final String KIND_READ = "read";
    public static final String KIND_WRITE = "write";
    public static final String KIND_RUN = "run";
    public static final String KIND_CHECK = "check";
}
