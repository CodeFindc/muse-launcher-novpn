package com.seekstars.muselauncher;

/**
 * 代理订阅源元数据（纯 Java，可单元测试）。
 */
public final class ProxySubscription {

    public final String id;
    public String name;
    /** 订阅 URL；手动粘贴多行节点导入时为空串 */
    public String url;
    /** 最近一次更新时间戳（毫秒） */
    public long updatedAtMs;
    /** 解析得到的有效节点数量 */
    public int nodeCount;
    /** 订阅格式（sing-box / clash / uri-list） */
    public String format;
    /** Subscription-Userinfo 响应头解析后的简要流量/到期信息（可选） */
    public String trafficInfo;

    public ProxySubscription(String id,
                             String name,
                             String url,
                             long updatedAtMs,
                             int nodeCount,
                             String format,
                             String trafficInfo) {
        this.id = id == null ? "" : id;
        this.name = name == null ? "" : name;
        this.url = url == null ? "" : url;
        this.updatedAtMs = updatedAtMs;
        this.nodeCount = Math.max(0, nodeCount);
        this.format = format == null ? "" : format;
        this.trafficInfo = trafficInfo == null ? "" : trafficInfo;
    }

    public boolean isRemote() {
        return url != null && !url.trim().isEmpty();
    }
}
