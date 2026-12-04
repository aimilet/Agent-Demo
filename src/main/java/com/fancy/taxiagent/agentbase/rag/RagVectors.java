/** 向量输入边界：上传与查询使用既有 1024 维模型，拒绝空、零向量和非有限值后再访问 ES。 */
package com.fancy.taxiagent.agentbase.rag;

import com.fancy.taxiagent.config.RagProperties;
import java.util.*;

public final class RagVectors {
    private RagVectors() {}
    /** 维度、有限性和非零范数一起验证，禁止错误模型响应生成可发布的余弦索引。 */
    public static List<Float> checked(float[] vector) {
        if (vector == null || vector.length != RagProperties.VECTOR_DIMENSIONS) throw new IllegalStateException("向量维度与知识库索引不一致");
        List<Float> result = new ArrayList<>(vector.length);
        double magnitude = 0;
        for (float value : vector) {
            if (!Float.isFinite(value)) throw new IllegalStateException("向量包含非有限数值");
            magnitude += (double) value * value; result.add(value);
        }
        if (magnitude == 0 || !Double.isFinite(magnitude)) throw new IllegalStateException("向量无法用于余弦检索");
        return List.copyOf(result);
    }
}
