package com.jizuz.mcpserver.tools;

import java.util.Set;

/**
 * 工具分类受控词表（spec: tool-governance-metadata）。
 *
 * <p>分类为治理维度（目录展示、指标 tag、未来调用方白名单），<b>不参与调用路由</b>——
 * 调用仍按工具名直达。新增分类须修改本词表常量并经评审，杜绝随手拼写漂移
 * （如 Member / membership 等大小写或近义变体会在启动期被 fail-fast 拒绝）。
 */
public final class ToolCategories {

    /** 健康科普域（search_knowledge_base）。 */
    public static final String HEALTH = "health";

    /** 天气域（get_weather）。 */
    public static final String WEATHER = "weather";

    /** 会员权益域（get_right_list / valid_right / appoint_service）。 */
    public static final String MEMBER = "member";

    /** 门店域（get_nearby_stores）。 */
    public static final String STORE = "store";

    private static final Set<String> ALL = Set.of(HEALTH, WEATHER, MEMBER, STORE);

    private ToolCategories() {
    }

    /** category 是否属于受控词表（null 视为不在）。 */
    public static boolean contains(String category) {
        return category != null && ALL.contains(category);
    }
}
