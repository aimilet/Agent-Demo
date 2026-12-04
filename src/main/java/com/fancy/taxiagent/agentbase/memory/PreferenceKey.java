/** 偏好白名单：仅允许当前产品能解释的车型和回复风格，常用地点继续由 UserPOI 管理。 */
package com.fancy.taxiagent.agentbase.memory;

import java.util.Map;
import java.util.Set;

public final class PreferenceKey {
    public static final Map<String, Set<String>> VALUES = Map.of(
            "vehicle_type", Set.of("1", "2", "3"),
            "reply_style", Set.of("concise", "detailed"));

    private PreferenceKey() {}

    public static boolean valid(String key, String value) {
        return key != null && value != null && VALUES.getOrDefault(key, Set.of()).contains(value);
    }
}
