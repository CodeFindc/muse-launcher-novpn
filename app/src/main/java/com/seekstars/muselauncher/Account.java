package com.seekstars.muselauncher;

import java.util.ArrayList;
import java.util.List;

public class Account {
    public final long id;
    public String name;
    /** 文字头像：1-2 个字符或 emoji，默认 "m"；设置图片头像后作为图片清除时的回退 */
    public String avatar = "m";

    /** 图片头像：true 时使用 AvatarStore 保存的 acct_<id>.png（照片/SVG 转换而来） */
    public boolean hasImage;

    /** 桌面快捷方式令牌：创建 pinned shortcut 时生成，启动时校验（防第三方 intent 冒开账号） */
    public String shortcutToken;
    /** 代理地址，空 = 跟随系统网络（支持 http/https/socks5 以及 vless/trojan/ss/hy2/vmess/tuic/singbox 协议） */
    public String proxy = "";
    /** 若代理来自订阅节点，记录所属订阅 ID（便于刷新订阅时自动同步同名节点） */
    public String proxySubId = "";
    /** 若代理来自订阅节点，记录节点备注名（用于 UI 展示与订阅刷新匹配） */
    public String proxyNodeName = "";
    /** 标签（侧栏可按标签搜索） */
    public List<String> tags = new ArrayList<>();
    /** 每账号持久化固定设备指纹种子（空表示未初始化；开启指纹隔离后自动生成并永久固定，可手动重置） */
    public String fpSeed = "";
    /** 每账号自定义时区（空=跟随系统，如 America/Los_Angeles、Asia/Tokyo） */
    public String fpTimezone = "";
    /** 每账号自定义语言（空=跟随系统，如 en-US、ja-JP、zh-CN） */
    public String fpLanguage = "";
    /** 每账号手动指定的设备型号（空=按种子自动匹配，如 PKC110、RMX5010、V2405A；覆盖安装永久保留） */
    public String fpDeviceModel = "";
    /** 登录态：运行时从 CookieManager 探测，不持久化 */
    public boolean logged;

    public Account(long id, String name) {
        this.id = id;
        this.name = name;
    }
}
