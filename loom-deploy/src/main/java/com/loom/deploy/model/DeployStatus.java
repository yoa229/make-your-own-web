package com.loom.deploy.model;

/** 一次部署的状态。 */
public enum DeployStatus {

    /** 正在写入产物 */
    DEPLOYING,

    /** 产物就位，可通过 URL 访问 */
    LIVE,

    /** 失败，站点保持原状 */
    FAILED,

    /** 已撤除，URL 立即 404 */
    REMOVED
}
