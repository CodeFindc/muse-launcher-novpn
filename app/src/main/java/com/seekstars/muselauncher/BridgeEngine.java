package com.seekstars.muselauncher;

import java.io.File;

/**
 * 本地 sing-box 桥接引擎抽象接口（便于单元测试注入 mock，不依赖原生 .so）。
 */
public interface BridgeEngine {

    /** 检查运行环境是否已内置可用内核（例如 libbox.aar）。 */
    boolean isAvailable();

    /** 使用给定的 sing-box JSON 配置启动本地纯代理服务（不含 TUN）。 */
    void start(File baseDir, File workDir, File tempDir, String configJson) throws Exception;

    /** 停止当前运行的服务并释放端口与资源。 */
    void stop();

    /** 当前引擎是否处于运行状态。 */
    boolean isRunning();
}
