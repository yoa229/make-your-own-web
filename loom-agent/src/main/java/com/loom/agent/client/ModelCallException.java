package com.loom.agent.client;

/** 模型调用失败（网络、鉴权、上游错误、空回复等）。 */
public class ModelCallException extends RuntimeException {

    public ModelCallException(String message) {
        super(message);
    }

    public ModelCallException(String message, Throwable cause) {
        super(message, cause);
    }
}
